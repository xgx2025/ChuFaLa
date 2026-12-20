package com.hope.chufala.infra.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.*;
import com.hope.chufala.agent.node.*;
import com.hope.chufala.config.ThreadPoolConfig;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.IPlanHistoryService;
import com.hope.chufala.task.PlanRecoveryTask;
import java.time.LocalDate;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

@EnabledIfEnvironmentVariable(named = "CHUFALA_TEST_REDIS_PORT", matches = "[0-9]+")
class PlanRecoveryRedisTest {
    @Test
    void rolloutPinsOnlyMatchingPlansAndNeverLeaksIntoLegacySelector() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var store = new RedisPlanTaskStore(redis, mapper);
        var next = new RedisPlanTaskStore(redis, mapper);
        var plan = new UserPlanDTO("杭州", 2, LocalDate.now(), 2, List.of(), 2000.0);
        var submitted = new java.util.HashMap<Long, String>();
        try {
            store.configure("python", "python", 5, "1,5", "test-only");
            for (long user : List.of(1L, 2L, 5L)) submitted.put(user, store.submitTask(user, plan));
            assertEquals("python-v2", next.getTask(submitted.get(1L)).getWorkflowVersion());
            for (long user : List.of(2L, 5L)) {
                var miss = next.getTask(submitted.get(user));
                assertEquals("java", miss.getEngine());
                assertEquals("java-v1", miss.getWorkflowVersion());
            }
            submitted.put(101L, next.submitTask(101L, plan));
            assertEquals("java-v1", store.getTask(submitted.get(101L)).getWorkflowVersion());
            next.configure("java", "python", 100, "", "test-only");
            submitted.put(201L, next.submitTask(201L, plan));
            assertEquals("java-select-v1", store.getTask(submitted.get(201L)).getWorkflowVersion());
            assertEquals("python", next.getTask(submitted.get(1L)).getEngine());
        } finally {
            submitted.forEach((user, id) -> store.cancel(id, user));
            next.stopHeartbeat();
            store.stopHeartbeat();
            factory.destroy();
        }
    }

    @Test
    void resumeAfterWorkerLossAndReconcileCommittedResult() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var original = new RedisPlanTaskStore(redis, mapper);
        var next = new RedisPlanTaskStore(redis, mapper);
        var pool = new ThreadPoolConfig().planNodeExecutor();
        pool.initialize();
        try {
            Long user = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
            var plan = new UserPlanDTO("杭州", 2, LocalDate.now(), 2, List.of(), 2000.0);
            String id = original.submitTask(user, plan);
            assertThrows(IllegalArgumentException.class, () -> original.submitTask(user, plan));
            assertTrue(original.startTask(original.getTask(id).execution()));
            var day = new DailyScheduleVO();
            day.setDay(1);
            day.setActivities(List.of());
            var summary = new BudgetSummaryVO();
            summary.setEstimateNote("已知费用估算");
            var itinerary = new TravelItineraryVO(List.of(day), summary);
            // 模拟升级前 next=4 的 Java 任务。旧 Redis 没有引擎、版本和步骤字段。
            var hash = redis.opsForHash();
            hash.delete("task:plan:" + id, "engine", "workflowVersion", "schemaVersion", "step", "attempt");
            hash.put("task:plan:" + id, "checkpoint", mapper.writeValueAsString(Map.of("next", 4,
                    "summary", "已生成路线", "attractions", List.of(), "hotels", List.of(), "itinerary", itinerary)));
            assertFalse(next.reclaim(id));
            original.stopHeartbeat();
            next.heartbeat();
            assertTrue(next.reclaim(id));
            assertFalse(original.completeTask(new PlanExecution(id, user, 1, "Save"), itinerary));
            var service = new AgentService();
            var history = mock(IPlanHistoryService.class);
            itinerary.setPlanId("9007199254740993");
            when(history.addHistory(anyString(), eq(user), any(), any(), anyString(), any())).thenReturn(itinerary);
            var routes = mock(PlanItineraryNode.class);
            var hotel = mock(RecommendHotelNode.class);
            var budget = mock(CalculateBudgetNode.class);
            setField(service, "planTaskStore", next);
            setField(service, "planProgressStreamManager", mock(PlanProgressStreamManager.class));
            setField(service, "planHistoryService", history);
            setField(service, "executor", pool);
            setField(service, "planItineraryNode", routes);
            setField(service, "recommendHotelNode", hotel);
            setField(service, "calculateBudgetNode", budget);
            when(hotel.apply(any())).thenAnswer(call -> {
                TravelPlanState state = call.getArgument(0);
                assertEquals("已生成路线", state.masterPlan());
                return Map.of(TravelPlanState.ITINERARY_SKELETON, state.itinerarySkeleton());
            });
            when(budget.apply(any())).thenReturn(Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary));
            service.planTravel(next.getTask(id).execution());
            assertEquals(TaskStatus.COMPLETED, next.getTask(id).getStatus(), next.getReplayState(id).failureMessage());
            verifyNoInteractions(routes);
            verify(hotel).apply(any());
            verify(history).addHistory(eq(id), eq(user), any(), any(), eq("已生成路线"), any());

            var committed = original.submitTask(user, plan);
            assertTrue(original.startTask(original.getTask(committed).execution()));
            hash.put("task:plan:" + committed, "step", "CalculateBudget");
            var originalTask = original.getTask(committed);
            var finalState = new TravelPlanState(Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary));
            original.checkpoint(originalTask.execution(), originalTask, finalState);
            assertThrows(CancellationException.class, () ->
                    original.checkpoint(originalTask.execution(), originalTask, finalState));
            assertFalse(next.cancel(committed, user));
            original.stopHeartbeat();
            assertTrue(next.reclaim(committed));
            when(history.findByTaskId(committed, user)).thenReturn(itinerary);
            service.planTravel(next.getTask(committed).execution());
            assertEquals(TaskStatus.COMPLETED, next.getTask(committed).getStatus());
            assertEquals(itinerary.getPlanId(), next.getReplayState(committed).result().getPlanId());
            verify(history, never()).addHistory(eq(committed), any(), any(), any(), any(), any());
            var candidates = mock(FetchCandidatesNode.class);
            var weather = mock(WeatherInquiryNode.class);
            var distances = mock(DistanceCalculationNode.class);
            setField(service, "fetchCandidatesNode", candidates);
            setField(service, "weatherInquiryNode", weather);
            setField(service, "distanceCalculationNode", distances);
            when(candidates.apply(any())).thenReturn(Map.of(TravelPlanState.CANDIDATE_HOTELS, List.of()));
            when(routes.apply(any(), eq(false))).thenReturn(Map.of(TravelPlanState.MASTER_PLAN, "已生成路线",
                    TravelPlanState.ITINERARY_SKELETON, itinerary));
            when(weather.apply(any())).thenReturn(Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary));
            when(distances.apply(any())).thenReturn(Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary));
            var fresh = next.submitTask(user, plan);
            service.planTravel(next.getTask(fresh).execution());
            assertEquals(TaskStatus.COMPLETED, next.getTask(fresh).getStatus(), next.getReplayState(fresh).failureMessage());
            assertEquals(itinerary.getPlanId(), next.getReplayState(fresh).result().getPlanId());
            var duringRun = next.submitTask(user, plan);
            when(budget.apply(any())).thenAnswer(call -> {
                assertTrue(next.cancel(duringRun, user));
                return Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary);
            });
            service.planTravel(next.getTask(duringRun).execution());
            assertEquals("已取消规划", next.getReplayState(duringRun).failureMessage());
            verify(history, never()).addHistory(eq(duringRun), any(), any(), any(), any(), any());
            doThrow(new PlanConstraintException("开放景点不足")).when(routes).apply(any(), eq(false));
            var conflict = next.submitTask(user, plan);
            service.planTravel(next.getTask(conflict).execution());
            assertTrue(next.getReplayState(conflict).failureMessage().contains("开放景点不足"));
            var cancelled = next.submitTask(user, plan);
            assertFalse(next.cancel(cancelled, -1L));
            assertTrue(next.cancel(cancelled, user));
            assertFalse(next.startTask(next.getTask(cancelled).execution()));
            assertEquals("已取消规划", next.getReplayState(cancelled).failureMessage());
        } finally {
            original.stopHeartbeat();
            next.stopHeartbeat();
            pool.shutdown();
            factory.destroy();
        }
    }

    @Test
    void fencesSameWorkerDuplicateWritesAndCompetingClaims() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var store = new RedisPlanTaskStore(redis, mapper);
        var other = new RedisPlanTaskStore(redis, mapper);
        var third = new RedisPlanTaskStore(redis, mapper);
        Long user = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        var plan = new UserPlanDTO("杭州", 2, LocalDate.now(), 2, List.of(), 2000.0);
        try {
            var id = store.submitTask(user, plan);
            var first = store.getTask(id);
            var stale = first.execution();
            assertTrue(store.startTask(stale));
            store.defer(stale);
            assertTrue(store.reclaim(id));
            var task = store.getTask(id);
            var run = task.execution();
            assertEquals(2, run.attempt());
            assertFalse(store.startTask(stale));
            assertTrue(store.startTask(run));
            var state = new TravelPlanState(Map.of(TravelPlanState.USER_PLAN, plan));
            assertThrows(CancellationException.class, () -> store.begin(stale));
            assertThrows(CancellationException.class, () -> store.checkpoint(stale, first, state));
            assertThrows(CancellationException.class, () -> store.begin(new PlanExecution(id, user+1, 2, run.step())));
            assertFalse(store.failTask(stale, "过期失败"));
            store.defer(stale);
            store.begin(run);
            store.checkpoint(run, task, state);
            assertEquals("PlanItinerary", store.restore(store.getTask(id)).nextStep());
            assertThrows(CancellationException.class, () -> store.checkpoint(run, task, state));
            assertFalse(store.failTask(run, "上一步迟到"));
            assertEquals(2, store.getReplayState(id).lastId());
            store.stopHeartbeat();
            var left = CompletableFuture.supplyAsync(() -> other.reclaim(id));
            var right = CompletableFuture.supplyAsync(() -> third.reclaim(id));
            assertNotEquals(left.get(), right.get());
            var winner = left.get() ? other : third;
            assertEquals(3, winner.getTask(id).getAttempt());
            winner.stopHeartbeat();
            assertFalse(store.reclaim(id));
            assertEquals(TaskStatus.FAILED, store.getTask(id).getStatus());
            assertEquals(3, store.getReplayState(id).lastId());

            var timeout = store.submitTask(user, plan);
            redis.opsForHash().put("task:plan:" + timeout, "createdAt", Long.toString(System.currentTimeMillis()-300001));
            assertFalse(other.reclaim(timeout));
            assertEquals(TaskStatus.FAILED, store.getTask(timeout).getStatus());

            var pending = store.submitTask(user, plan);
            store.stopHeartbeat();
            redis.opsForZSet().add("plan:active", pending, 0);
            var saturated = mock(TravelPlanningEngine.class);
            doThrow(new RejectedExecutionException()).when(saturated).planTravel(any());
            new PlanRecoveryTask(other, saturated).recover();
            assertEquals("恢复队列已满，请重新提交", store.getReplayState(pending).failureMessage());

            var rejected = new PlanningService(saturated, store, null, null);
            assertThrows(RejectedExecutionException.class, () -> rejected.submit(user, plan));
            var fresh = store.submitTask(user, plan);
            assertTrue(store.cancel(fresh, user));
        } finally {
            store.stopHeartbeat();
            other.stopHeartbeat();
            third.stopHeartbeat();
            factory.destroy();
        }
    }

    @Test
    void savingAndCancellationHaveOneWinnerAndOnlyCurrentAttemptCanComplete() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var store = new RedisPlanTaskStore(redis, new ObjectMapper().findAndRegisterModules());
        Long user = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        var plan = new UserPlanDTO("杭州", 2, LocalDate.now(), 2, List.of(), 2000.0);
        try {
            for (int i = 0; i < 12; i++) {
                String id = store.submitTask(user, plan);
                var key = "task:plan:" + id;
                redis.opsForHash().put(key, "step", "CalculateBudget");
                var task = store.getTask(id);
                var run = task.execution();
                assertTrue(store.startTask(run));
                var summary = new BudgetSummaryVO();
                summary.setEstimateNote("已知费用估算");
                var state = new TravelPlanState(Map.of(TravelPlanState.MASTER_PLAN, "封存结果",
                        TravelPlanState.ITINERARY_SKELETON, new TravelItineraryVO(List.of(), summary)));
                var save = CompletableFuture.supplyAsync(() -> {
                    try {
                        store.checkpoint(run, task, state);
                        return true;
                    } catch (CancellationException lost) {
                        return false;
                    }
                });
                var cancel = i == 0 ? CompletableFuture.completedFuture(false)
                        : CompletableFuture.supplyAsync(() -> store.cancel(id, user));
                assertNotEquals(save.get(), cancel.get());
                if (cancel.get()) {
                    assertEquals("已取消规划", store.getReplayState(id).failureMessage());
                    assertFalse(redis.opsForHash().hasKey(key, "checkpoint"));
                    assertEquals(1, store.getReplayState(id).lastId());
                    continue;
                }
                var frozen = store.getTask(id);
                assertFalse(store.cancel(id, user));
                store.defer(frozen.execution());
                assertTrue(store.reclaim(id));
                var current = store.getTask(id);
                assertTrue(store.startTask(current.execution()));
                assertThrows(CancellationException.class, () -> store.frozen(frozen.execution(), frozen));
                assertFalse(store.completeTask(frozen.execution(), new TravelItineraryVO()));
                assertFalse(store.failTask(current.execution(), "失败不能覆盖保存"));
                assertEquals("封存结果", store.frozen(current.execution(), current).summary());
                var result = new TravelItineraryVO();
                result.setPlanId("18");
                assertTrue(store.completeTask(current.execution(), result));
                assertFalse(store.completeTask(current.execution(), result));
                assertEquals(2, store.getReplayState(id).lastId());
            }
        } finally {
            store.stopHeartbeat();
            factory.destroy();
        }
    }
}
