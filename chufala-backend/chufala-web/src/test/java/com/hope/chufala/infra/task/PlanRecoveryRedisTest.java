package com.hope.chufala.infra.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.*;
import com.hope.chufala.agent.node.*;
import com.hope.chufala.config.ThreadPoolConfig;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.IPlanHistoryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

@EnabledIfEnvironmentVariable(named = "CHUFALA_TEST_REDIS_PORT", matches = "[0-9]+")
class PlanRecoveryRedisTest {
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
            assertTrue(original.startTask(id));
            var day = new DailyScheduleVO();
            day.setDay(1);
            day.setActivities(List.of());
            var itinerary = new TravelItineraryVO(List.of(day), null);
            var snapshot = new RedisPlanTaskStore.Checkpoint(4, "已生成路线", List.of(), List.of(), itinerary);
            original.checkpoint(id, snapshot, false);
            assertFalse(next.reclaim(id));
            original.stopHeartbeat();
            next.heartbeat();
            assertTrue(next.reclaim(id));
            assertFalse(original.completeTask(id, itinerary));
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
            service.planTravel(id, user);
            assertEquals(TaskStatus.COMPLETED, next.getTask(id).getStatus(), next.getReplayState(id).failureMessage());
            verifyNoInteractions(routes);
            verify(hotel).apply(any());
            verify(history).addHistory(eq(id), eq(user), any(), any(), eq("已生成路线"), any());

            var committed = original.submitTask(user, plan);
            assertTrue(original.startTask(committed));
            original.checkpoint(committed, new RedisPlanTaskStore.Checkpoint(6, "已生成路线", List.of(), List.of(), itinerary), true);
            assertFalse(next.cancel(committed, user));
            original.stopHeartbeat();
            assertTrue(next.reclaim(committed));
            when(history.findByTaskId(committed, user)).thenReturn(itinerary);
            service.planTravel(committed, user);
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
            when(routes.apply(any())).thenReturn(Map.of(TravelPlanState.MASTER_PLAN, "已生成路线",
                    TravelPlanState.ITINERARY_SKELETON, itinerary));
            when(weather.apply(any())).thenReturn(Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary));
            when(distances.apply(any())).thenReturn(Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary));
            var fresh = next.submitTask(user, plan);
            service.planTravel(fresh, user);
            assertEquals(TaskStatus.COMPLETED, next.getTask(fresh).getStatus(), next.getReplayState(fresh).failureMessage());
            assertEquals(itinerary.getPlanId(), next.getReplayState(fresh).result().getPlanId());
            var duringRun = next.submitTask(user, plan);
            when(budget.apply(any())).thenAnswer(call -> {
                assertTrue(next.cancel(duringRun, user));
                return Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary);
            });
            service.planTravel(duringRun, user);
            assertEquals("已取消规划", next.getReplayState(duringRun).failureMessage());
            verify(history, never()).addHistory(eq(duringRun), any(), any(), any(), any(), any());
            doThrow(new PlanConstraintException("开放景点不足")).when(routes).apply(any());
            var conflict = next.submitTask(user, plan);
            service.planTravel(conflict, user);
            assertTrue(next.getReplayState(conflict).failureMessage().contains("开放景点不足"));
            var cancelled = next.submitTask(user, plan);
            assertFalse(next.cancel(cancelled, -1L));
            assertTrue(next.cancel(cancelled, user));
            assertFalse(next.startTask(cancelled));
            assertEquals("已取消规划", next.getReplayState(cancelled).failureMessage());
        } finally {
            original.stopHeartbeat();
            next.stopHeartbeat();
            pool.shutdown();
            factory.destroy();
        }
    }
}
