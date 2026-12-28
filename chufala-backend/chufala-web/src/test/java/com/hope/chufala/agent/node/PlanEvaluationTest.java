package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.tool.QWeatherClient;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 规划规则评测，固定杭州候选快照，模拟外部响应，不调用真实模型。 */
class PlanEvaluationTest {
    private static final LocalDate DATE = LocalDate.of(2030, 4, 1);
    private final UserPlanDTO plan = new UserPlanDTO("杭州", 2, DATE, 3, List.of(), 5000.0);

    private TravelPlanState fixture(Double ticket, Double room) {
        var days = new ArrayList<DailyScheduleVO>();
        for (int i = 1; i <= plan.getDayNum(); i++) {
            var day = new DailyScheduleVO();
            day.setDay(i);
            var activity = new AttractionInfoVO();
            activity.setId(Integer.toString(i));
            activity.setName("景点" + i);
            activity.setPrice(ticket);
            day.setActivities(List.of(activity));
            var hotel = new HotelInfoVO();
            hotel.setId(7L);
            hotel.setPrice(room);
            day.setRecommendHotels(List.of(hotel));
            days.add(day);
        }
        return new TravelPlanState(Map.of(TravelPlanState.USER_PLAN, plan, TravelPlanState.TASK_ID, "mock-v2",
                TravelPlanState.ITINERARY_SKELETON, new TravelItineraryVO(days, null)));
    }

    @Test
    void legacyBudgetReplacesFirstHotelBeforeSave() throws Exception {
        var fixture = new BudgetFixture();
        var state = fixture.state();
        var first = state.itinerarySkeleton().getDailySchedules().get(0);
        assertEquals(201L, first.getRecommendHotels().get(0).getId());
        var result = TripBudget.calculate(state, fixture.estimates());
        assertTrue(result.isHotelAdjusted());
        assertEquals(990d, result.getTotal());
        assertEquals(202L, first.getRecommendHotels().get(0).getId());
    }

    @Test
    void estimateAndRevisionsAreIsolatedFromTheOriginalAndEachOther() throws Exception {
        var fixture = new BudgetFixture();
        var state = fixture.state();
        var mapper = new ObjectMapper();
        var original = mapper.valueToTree(state.itinerarySkeleton());
        var quote = TripBudget.estimate(state, fixture.estimates());
        assertEquals(fixture.sample.at("/expected/original/totalCents").longValue(), Math.round(quote.getTotal() * 100));
        assertEquals(11000L, quote.getOverBudget().movePointRight(2).longValueExact());
        assertFalse(quote.isHotelAdjusted());
        assertTrue(quote.getMissing().isEmpty());
        for (String direction : List.of("lodging", "tickets")) {
            var expected = fixture.sample.at("/expected/" + direction);
            var change = direction.equals("lodging")
                    ? new BudgetRevision.Change(direction, 1, "201", "202", 12000)
                    : new BudgetRevision.Change(direction, 1, "101", "103", 14000);
            var updated = BudgetRevision.preview(state, change, Set.of(), Set.of(), mapper);
            var first = updated.getDailySchedules().get(0);
            assertEquals(expected.path("totalCents").longValue(), Math.round(updated.getBudgetSummary().getTotal() * 100));
            assertEquals(expected.path("firstStop").asText(), first.getActivities().get(0).getId());
            assertEquals(expected.path("hotel").asText(), first.getRecommendHotels().get(0).getId().toString());
            assertEquals(state.itinerarySkeleton().getDailySchedules().get(1), updated.getDailySchedules().get(1));
            if (direction.equals("tickets")) assertEquals("10:00", first.getActivities().get(0).getVisit().start());
            first.getActivities().get(0).setPrice(0d);
            first.getRecommendHotels().get(0).setPrice(0d);
            assertEquals(original, mapper.valueToTree(state.itinerarySkeleton()));
        }
    }

    @Test
    void rejectInvalidBudgetChanges() throws Exception {
        var fixture = new BudgetFixture();
        var state = fixture.state();
        var mapper = new ObjectMapper();
        var move = new BudgetRevision.Change("tickets", 1, "101", "103", 14000);
        for (var change : List.of(
                new BudgetRevision.Change("tickets", 1, "101", "103", 14001),
                new BudgetRevision.Change("tickets", 1, "101", "102", 16000),
                new BudgetRevision.Change("tickets", 1, "101", "999", 10000),
                new BudgetRevision.Change("lodging", 2, "201", "202", 12000),
                new BudgetRevision.Change("tickets", 2, "102", "103", 1000))) {
            assertThrows(PlanConstraintException.class,
                    () -> BudgetRevision.preview(state, change, Set.of(), Set.of(), mapper));
        }
        assertThrows(PlanConstraintException.class,
                () -> BudgetRevision.preview(state, move, Set.of("101"), Set.of(), mapper));
        assertThrows(PlanConstraintException.class, () -> BudgetRevision.preview(state,
                new BudgetRevision.Change("lodging", 1, "201", "202", 12000), Set.of(), Set.of(1), mapper));
        fixture.places.get(2).setPrice(null);
        assertThrows(PlanConstraintException.class,
                () -> BudgetRevision.preview(state, move, Set.of(), Set.of(), mapper));
        fixture.places.get(2).setPrice(30d);
        fixture.places.get(2).setOpenTime("10:00-10:10");
        assertThrows(PlanConstraintException.class,
                () -> BudgetRevision.preview(state, move, Set.of(), Set.of(), mapper));
    }

    @ParameterizedTest
    @CsvSource({"1,1,1,50,300,50", "3,2,1,0,300,600", "3,4,2,10,200,920",
            "4,3,1,0.1,0.2,1.8", "2,2,2,15.20,212.35,485.50"})
    void normal(int days, int people, int rooms, double ticket, double price, double expected) {
        plan.setDayNum(days);
        plan.setPeople(people);
        plan.setRoomCount(rooms);
        plan.validate();
        var summary = TripBudget.calculate(fixture(ticket, price), null);
        assertEquals(expected, summary.getTotal());
        assertEquals((days - 1) * rooms, summary.getRoomNights());
    }

    @ParameterizedTest
    @ValueSource(strings = {"dates", "rooms", "days", "people", "preferences"})
    void conflict(String input) {
        switch (input) {
            case "dates" -> plan.setCheckIn(DATE.plusDays(3));
            case "rooms" -> plan.setRoomCount(3);
            case "days" -> plan.setDayNum(15);
            case "people" -> plan.setPeople(0);
            case "preferences" -> plan.setPreferences(List.of("景".repeat(33)));
        }
        assertThrows(IllegalArgumentException.class, plan::validate);
    }

    @ParameterizedTest
    @CsvSource({",300,600,5", "50,,300,4", ",,0,7", "-1,100,200,5", "20,-1,120,4"})
    void missingOrNegativePricesDoNotBecomeFree(Double ticket, Double price, double subtotal, int missing) {
        var result = TripBudget.calculate(fixture(ticket, price), null);
        assertEquals(subtotal, result.getTotal());
        assertEquals(missing, result.getMissing().size());
        assertTrue(result.getBreakdown().stream().allMatch(item -> item.getAmount() > 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"timeout", "empty", "bad-json", "old-date", "missing-temp"})
    void weatherUnavailable(String failure) throws Exception {
        var maps = mock(QWeatherClient.class);
        var query = when(maps.getWeather("杭州"));
        switch (failure) {
            case "timeout" -> query.thenThrow(new java.net.http.HttpTimeoutException("timeout"));
            case "empty" -> query.thenReturn("{}");
            case "old-date" -> query.thenReturn("""
                    {"days":[{"forecastStartTime":"2029-04-01T00:00+08:00","daytime":{"condition":{"text":"晴"}},
                    "temperatureMax":{"value":18,"unit":"°C"},"temperatureMin":{"value":12,"unit":"°C"}}]}
                    """);
            case "missing-temp" -> query.thenReturn("""
                    {"days":[{"forecastStartTime":"2030-04-01T00:00+08:00","daytime":{"condition":{"text":"晴"}}}]}
                    """);
            default -> query.thenReturn("{");
        }
        var state = fixture(0.0, 300.0);
        IncompleteModelOutputTest.applyWeather(new ForecastService(maps, new ObjectMapper()),state);
        assertTrue(state.itinerarySkeleton().getDailySchedules().stream()
                .allMatch(day -> "暂无预报".equals(day.getWeather()) && day.getTemperature() == null));
        assertEquals(600.0, TripBudget.calculate(state, null).getTotal());
    }
}
