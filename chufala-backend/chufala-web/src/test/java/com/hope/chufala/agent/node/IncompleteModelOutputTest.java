package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.tool.MapTools;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IncompleteModelOutputTest {
    private final UserPlanDTO plan = new UserPlanDTO("杭州", 2,
            LocalDate.of(2026, 10, 20), 2, List.of(), 2000.0);

    @Test
    void fewerWeatherDaysLeaveMissingDaysUnspecified() throws Exception {
        var maps = mock(MapTools.class);
        var progress = mock(PlanProgressStreamManager.class);
        WeatherInquiryNode node = new WeatherInquiryNode(maps, new ObjectMapper(), progress);
        when(maps.getWeather("杭州")).thenReturn(Mono.just("""
                {"forecasts":[{"casts":[{"date":"2026-10-21","dayweather":"晴天","daytemp":"20","nighttemp":"10"}]}]}
                """));
        var itinerary = itinerary(2);
        node.apply(state(itinerary));
        assertEquals("暂无预报", itinerary.getDailySchedules().get(0).getWeather());
        assertEquals("晴天", itinerary.getDailySchedules().get(1).getWeather());
        assertEquals("10～20℃", itinerary.getDailySchedules().get(1).getTemperature());
        assertNotNull(itinerary.getDailySchedules().get(1).getWeatherQueriedAt());
        when(maps.getWeather("杭州")).thenReturn(Mono.error(new IllegalStateException()));
        node.apply(state(itinerary));
        assertNull(itinerary.getDailySchedules().get(1).getTemperature());
    }

    @Test
    void fewerHotelDaysDoNotInterruptBudgetStage() throws Exception {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        PlanProgressStreamManager progress = mock(PlanProgressStreamManager.class);
        RecommendHotelNode node = new RecommendHotelNode();
        ReflectionTestUtils.setField(node, "chatClient", client);
        ReflectionTestUtils.setField(node, "planProgressStreamManager", progress);
        when(client.prompt().system(anyString()).user(anyString()).call()
                .responseEntity(RecommendHotelNode.HotelList.class))
                .thenReturn(new ResponseEntity<>(null, new RecommendHotelNode.HotelList(List.of(
                        new RecommendHotelNode.DailyHotel(List.of("1"), List.of("酒店"))))));
        TravelItineraryVO itinerary = itinerary(2);

        HotelInfoVO candidate = new HotelInfoVO();
        candidate.setId(1L);
        var input = new TravelPlanState(Map.of(TravelPlanState.TASK_ID, "task-1", TravelPlanState.USER_PLAN, plan,
                TravelPlanState.ITINERARY_SKELETON, itinerary, TravelPlanState.CANDIDATE_HOTELS, List.of(candidate)));
        node.apply(input);

        assertEquals(1, itinerary.getDailySchedules().get(0).getRecommendHotels().size());
        assertNull(itinerary.getDailySchedules().get(1).getRecommendHotels());
        verify(progress).stageCompleted(eq("task-1"), eq("stays"), anyString(), eq("已为 1 天安排酒店候选"));
        candidate.setId(2L);
        assertThrows(PlanConstraintException.class, () -> node.apply(input));
    }

    @Test
    void singleBudgetCategoryStillProducesFiniteTotal() throws Exception {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        PlanProgressStreamManager progress = mock(PlanProgressStreamManager.class);
        CalculateBudgetNode node = new CalculateBudgetNode();
        ReflectionTestUtils.setField(node, "chatClient", client);
        ReflectionTestUtils.setField(node, "planProgressStreamManager", progress);
        when(client.prompt().system(anyString()).user(anyString()).call()
                .responseEntity(CalculateBudgetNode.TravelBudget.class))
                .thenReturn(new ResponseEntity<>(null, new CalculateBudgetNode.TravelBudget(List.of(
                        new CalculateBudgetNode.TravelBudget.Budget("交通费用", 100.0)))));
        TravelItineraryVO itinerary = itinerary(1);
        AttractionInfoVO attraction = new AttractionInfoVO();
        attraction.setPrice(50.0);
        itinerary.getDailySchedules().get(0).setActivities(List.of(attraction));

        node.apply(state(itinerary));

        assertEquals(200.0, itinerary.getBudgetSummary().getTotal());
        assertTrue(itinerary.getBudgetSummary().getMissing().contains("第1晚房价"));
        assertEquals(2, itinerary.getBudgetSummary().getBreakdown().size());
        assertTrue(Double.isFinite(itinerary.getBudgetSummary().getTotal()));
        verify(progress).stageCompleted(eq("task-1"), eq("budget"), anyString(), anyString());
    }

    @Test
    void estimateUsesRoomNightsAndOnlyRevisesHotels() {
        plan.setDayNum(3);
        var itinerary = itinerary(3);
        var hotel = new HotelInfoVO();
        hotel.setPrice(300.0);
        itinerary.getDailySchedules().forEach(d -> d.setRecommendHotels(List.of(hotel)));
        assertEquals(600.0, CalculateBudgetNode.calculate(state(itinerary), null).getTotal());
        plan.setRoomCount(2);
        plan.setCheckIn(plan.getStartDate().plusDays(1));
        plan.setCheckOut(plan.getStartDate().plusDays(2));
        plan.setBudget(300.0);
        var cheap = new HotelInfoVO();
        cheap.setPrice(200.0);
        var input = new TravelPlanState(Map.of(TravelPlanState.USER_PLAN, plan,
                TravelPlanState.ITINERARY_SKELETON, itinerary, TravelPlanState.CANDIDATE_HOTELS, List.of(cheap)));
        var estimate = CalculateBudgetNode.calculate(input, null);
        assertEquals(400.0, estimate.getTotal());
        assertEquals(100, estimate.getOverBudget().intValueExact());
        assertTrue(estimate.isHotelAdjusted());
    }

    @Test
    void distanceUsesMinutesAndPreservesRemainder() {
        assertEquals("1分钟", DistanceCalculationNode.estimateTime(0));
        assertEquals("6分钟", DistanceCalculationNode.estimateTime(1));
        assertEquals("10分钟", DistanceCalculationNode.estimateTime(10.0 / 6));
        assertEquals("1小时6分钟", DistanceCalculationNode.estimateTime(11));
    }

    private TravelPlanState state(TravelItineraryVO itinerary) {
        return new TravelPlanState(Map.of(TravelPlanState.TASK_ID, "task-1",
                TravelPlanState.USER_PLAN, plan, TravelPlanState.MASTER_PLAN, "测试行程",
                TravelPlanState.ITINERARY_SKELETON, itinerary));
    }

    private TravelItineraryVO itinerary(int days) {
        List<DailyScheduleVO> schedules = new ArrayList<>();
        for (int day = 1; day <= days; day++) {
            DailyScheduleVO schedule = new DailyScheduleVO();
            schedule.setDay(day);
            schedule.setActivities(List.of());
            schedules.add(schedule);
        }
        TravelItineraryVO itinerary = new TravelItineraryVO();
        itinerary.setDailySchedules(schedules);
        return itinerary;
    }
}
