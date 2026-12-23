package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.tool.MapTools;
import com.hope.chufala.agent.TravelPlanState;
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
        ForecastService node = new ForecastService(maps, new ObjectMapper());
        when(maps.getWeather("杭州")).thenReturn(Mono.just("""
                {"forecasts":[{"casts":[{"date":"2026-10-21","dayweather":"晴天","daytemp":"20","nighttemp":"10"}]}]}
                """));
        var itinerary = itinerary(2);
        applyWeather(node,state(itinerary));
        assertEquals("暂无预报", itinerary.getDailySchedules().get(0).getWeather());
        assertEquals("晴天", itinerary.getDailySchedules().get(1).getWeather());
        assertEquals("10～20℃", itinerary.getDailySchedules().get(1).getTemperature());
        assertNotNull(itinerary.getDailySchedules().get(1).getWeatherQueriedAt());
        when(maps.getWeather("杭州")).thenReturn(Mono.error(new IllegalStateException()));
        applyWeather(node,state(itinerary));
        assertNull(itinerary.getDailySchedules().get(1).getTemperature());
    }

    @Test
    void fewerHotelDaysDoNotInterruptBudgetStage() throws Exception {
        var result = new HotelAssignment.HotelList(List.of(
                new HotelAssignment.DailyHotel(List.of("1"), List.of("酒店"))));
        TravelItineraryVO itinerary = itinerary(2);

        HotelInfoVO candidate = new HotelInfoVO();
        candidate.setId(1L);
        var nights = itinerary.getDailySchedules().subList(0,1);
        HotelAssignment.assign(nights,Map.of("1",candidate),result);

        assertEquals(1, itinerary.getDailySchedules().get(0).getRecommendHotels().size());
        assertNull(itinerary.getDailySchedules().get(1).getRecommendHotels());
        candidate.setId(2L);
        assertThrows(PlanConstraintException.class, () -> HotelAssignment.assign(nights,Map.of("2",candidate),result));
    }

    @Test
    void singleBudgetCategoryStillProducesFiniteTotal() throws Exception {
        TravelItineraryVO itinerary = itinerary(1);
        AttractionInfoVO attraction = new AttractionInfoVO();
        attraction.setPrice(50.0);
        itinerary.getDailySchedules().get(0).setActivities(List.of(attraction));

        itinerary.setBudgetSummary(TripBudget.calculate(state(itinerary),
                new TripBudget.TravelBudget(List.of(new TripBudget.TravelBudget.Budget("交通费用", 100.0)))));

        assertEquals(200.0, itinerary.getBudgetSummary().getTotal());
        assertTrue(itinerary.getBudgetSummary().getMissing().contains("第1晚房价"));
        assertEquals(2, itinerary.getBudgetSummary().getBreakdown().size());
        assertTrue(Double.isFinite(itinerary.getBudgetSummary().getTotal()));
    }

    @Test
    void estimateUsesRoomNightsAndOnlyRevisesHotels() {
        plan.setDayNum(3);
        var itinerary = itinerary(3);
        var hotel = new HotelInfoVO();
        hotel.setPrice(300.0);
        itinerary.getDailySchedules().forEach(d -> d.setRecommendHotels(List.of(hotel)));
        assertEquals(600.0, TripBudget.calculate(state(itinerary), null).getTotal());
        plan.setRoomCount(2);
        plan.setCheckIn(plan.getStartDate().plusDays(1));
        plan.setCheckOut(plan.getStartDate().plusDays(2));
        plan.setBudget(300.0);
        var cheap = new HotelInfoVO();
        cheap.setPrice(200.0);
        var input = new TravelPlanState(Map.of(TravelPlanState.USER_PLAN, plan,
                TravelPlanState.ITINERARY_SKELETON, itinerary, TravelPlanState.CANDIDATE_HOTELS, List.of(cheap)));
        var estimate = TripBudget.calculate(input, null);
        assertEquals(400.0, estimate.getTotal());
        assertEquals(100, estimate.getOverBudget().intValueExact());
        assertTrue(estimate.isHotelAdjusted());
    }

    @Test
    void centsRoundOnceAndUnknownIsNotFree() {
        assertNull(PythonPlanClient.cents(null));
        assertEquals(0L,PythonPlanClient.cents(0d));
        assertEquals(101L,PythonPlanClient.cents(1.005));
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
    static void applyWeather(ForecastService service, TravelPlanState state) {
        var forecast = service.query(state);
        for (var day : state.itinerarySkeleton().getDailySchedules()) {
            var date = state.userPlan().getStartDate().plusDays(day.getDay()-1).toString();
            var cast = forecast.get(date);
            PythonPlanClient.setForecast(day, date, "高德地图 MCP", "2030-01-01T00:00:00Z", cast == null ? null :
                    new TravelPlanState.Forecast(date,cast.get("dayweather").asText(),cast.get("daytemp").asText(),
                            cast.get("nighttemp").asText()));
        }
    }
}
