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
    void skipsMultiplePagesOfLegacyAndUnknownTasksBeforeAnyMutation() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var store = new RedisPlanTaskStore(redis, mapper);
        var next = new RedisPlanTaskStore(redis, mapper);
        var plan = new UserPlanDTO("杭州", 2, LocalDate.now(), 2, List.of(), 2000.0);
        var keys = new java.util.ArrayList<String>();
        try {
            var versions = List.of("legacy", "java-legacy", "java-v1", "java-select-v1", "python-v1", "unknown", "schema");
            for (int i = 0; i < 205; i++) {
                String id = java.util.UUID.randomUUID().toString();
                String key = "task:plan:" + id;
                keys.add(key);
                var version = versions.get(i % versions.size());
                var fields = new java.util.HashMap<String,String>();
                fields.putAll(Map.of("taskId", id, "userId", "7", "status", "PENDING", "createdAt", "1",
                        "workerId", "lost", "checkpoint", "{\"next\":4}", "step", "FetchCandidates", "attempt", "1"));
                if (!version.equals("legacy")) {
                    fields.put("engine", version.startsWith("java") ? "java" : "python");
                    fields.put("workflowVersion", version.equals("schema") ? "python-v2" : version);
                    fields.put("schemaVersion", version.equals("schema") ? "2" : "1");
                } else fields.remove("step");
                if (i % 2 == 0) fields.put("saving", "1");
                redis.opsForHash().putAll(key, fields);
                redis.opsForZSet().add("plan:active", id, 1);
                assertFalse(next.reclaim(id));
                var stale = new PlanExecution(id, 7L, 1, "FetchCandidates");
                assertFalse(next.startTask(stale));
                assertFalse(next.cancel(id, 7L));
                assertFalse(next.failTask(stale, "late"));
                next.defer(stale);
                assertEquals(fields, redis.opsForHash().entries(key));
                assertEquals(1d, redis.opsForZSet().score("plan:active", id));
            }
            var current = store.submitTask(12L, plan);
            var second = store.submitTask(13L, plan);
            assertEquals("python-v2", store.getTask(second).getWorkflowVersion());
            assertTrue(store.cancel(second, 13L));
            redis.opsForZSet().add("plan:active", current, 2);
            store.stopHeartbeat();
            var engine = mock(TravelPlanningEngine.class);
            new PlanRecoveryTask(next, engine).recover();
            verify(engine).planTravel(new PlanExecution(current,12L,2,"FetchCandidates"));
            assertTrue(next.cancel(current, 12L));
        } finally {
            for (String key : keys) {
                redis.opsForZSet().remove("plan:active", key.substring("task:plan:".length()));
                redis.delete(key);
            }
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
            var hash = redis.opsForHash();
            hash.put("task:plan:" + id, "step", "RecommendHotel");
            hash.put("task:plan:" + id, "checkpoint", mapper.writeValueAsString(
                    new RedisPlanTaskStore.Checkpoint("python-v2",1,"RecommendHotel","已生成路线",
                            List.of(),List.of(),itinerary,null)));
            assertFalse(next.reclaim(id));
            original.stopHeartbeat();
            next.heartbeat();
            assertTrue(next.reclaim(id));
            assertFalse(original.completeTask(new PlanExecution(id, user, 1, "Save"), itinerary));
            var service = new AgentService();
            var history = mock(IPlanHistoryService.class);
            itinerary.setPlanId("9007199254740993");
            when(history.addHistory(anyString(), eq(user), any(), any(), anyString(), any())).thenReturn(itinerary);
            var python = mock(PythonPlanClient.class);
            setField(service, "python", python);
            setField(service, "planTaskStore", next);
            setField(service, "planProgressStreamManager", mock(PlanProgressStreamManager.class));
            setField(service, "planHistoryService", history);
            setField(service, "executor", pool);
            when(python.advance(any(),any(),anyLong())).thenAnswer(call -> {
                TravelPlanState state = call.getArgument(1);
                assertEquals("已生成路线", state.masterPlan());
                return Map.of(TravelPlanState.ITINERARY_SKELETON, state.itinerarySkeleton());
            });
            service.planTravel(next.getTask(id).execution());
            assertEquals(TaskStatus.COMPLETED, next.getTask(id).getStatus(), next.getReplayState(id).failureMessage());
            verify(python,times(2)).advance(any(),any(),anyLong());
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
            doReturn(Map.of(TravelPlanState.MASTER_PLAN,"已生成路线",TravelPlanState.ITINERARY_SKELETON,itinerary))
                    .when(python).advance(any(),any(),anyLong());
            var fresh = next.submitTask(user, plan);
            service.planTravel(next.getTask(fresh).execution());
            assertEquals(TaskStatus.COMPLETED, next.getTask(fresh).getStatus(), next.getReplayState(fresh).failureMessage());
            assertEquals(itinerary.getPlanId(), next.getReplayState(fresh).result().getPlanId());
            var duringRun = next.submitTask(user, plan);
            doAnswer(call -> {
                assertTrue(next.cancel(duringRun, user));
                return Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary);
            }).when(python).advance(argThat(r -> "CalculateBudget".equals(r.step())),any(),anyLong());
            service.planTravel(next.getTask(duringRun).execution());
            assertEquals("已取消规划", next.getReplayState(duringRun).failureMessage());
            verify(history, never()).addHistory(eq(duringRun), any(), any(), any(), any(), any());
            doThrow(new PlanConstraintException("开放景点不足")).when(python).advance(argThat(r -> "PlanItinerary".equals(r.step())),any(),anyLong());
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
