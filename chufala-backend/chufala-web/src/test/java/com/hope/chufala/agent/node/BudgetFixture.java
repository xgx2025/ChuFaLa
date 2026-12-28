package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 与 Python 共同使用预算节点的原始输入，金额按分存储。 */
final class BudgetFixture {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final JsonNode sample;
    final UserPlanDTO plan;
    final List<AttractionInfoVO> places = new ArrayList<>();
    final List<HotelInfoVO> hotels = new ArrayList<>();

    BudgetFixture() throws IOException {
        sample = json.readTree(getClass().getResource("/budget/hangzhou.json"));
        ObjectNode input = sample.get("plan").deepCopy();
        input.put("budget", input.remove("budgetCents").longValue() / 100.0);
        plan = json.treeToValue(input, UserPlanDTO.class);
        plan.validate();
        for (var item : sample.at("/state/attractions")) {
            ObjectNode place = item.deepCopy();
            place.put("price", place.remove("priceCents").longValue() / 100.0);
            places.add(json.treeToValue(place, AttractionInfoVO.class));
        }
        for (var item : sample.at("/state/hotels")) {
            ObjectNode hotel = item.deepCopy();
            hotel.put("price", hotel.remove("priceCents").longValue() / 100.0);
            var position = hotel.remove("position");
            hotel.put("longitude", position.get(0).doubleValue());
            hotel.put("latitude", position.get(1).doubleValue());
            hotels.add(json.treeToValue(hotel, HotelInfoVO.class));
        }
    }

    TravelPlanState state() {
        var days = new ArrayList<DailyScheduleVO>();
        for (var row : sample.at("/state/routes")) {
            var day = new DailyScheduleVO();
            day.setDay(days.size() + 1);
            var stops = new ArrayList<AttractionInfoVO>();
            for (var id : row) {
                stops.add(places.stream().filter(p -> id.asText().equals(p.getId())).findFirst().orElseThrow());
            }
            day.setActivities(stops);
            if (plan.needsRoom(day.getDay())) day.setRecommendHotels(List.copyOf(hotels));
            days.add(day);
        }
        return new TravelPlanState(Map.of(TravelPlanState.USER_PLAN, plan,
                TravelPlanState.CANDIDATE_ATTRACTIONS, places, TravelPlanState.CANDIDATE_HOTELS, hotels,
                TravelPlanState.ITINERARY_SKELETON, new TravelItineraryVO(days, null)));
    }

    TripBudget.TravelBudget estimates() {
        return new TripBudget.TravelBudget(TripTiming.estimates(plan).entrySet().stream()
                .map(e -> new TripBudget.TravelBudget.Budget(e.getKey(), e.getValue() / 100.0)).toList());
    }
}
