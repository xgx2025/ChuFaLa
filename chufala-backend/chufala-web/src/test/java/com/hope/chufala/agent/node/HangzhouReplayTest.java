package com.hope.chufala.agent.node;

import com.hope.chufala.model.dto.UserPlanDTO;
import java.nio.charset.StandardCharsets;
import com.hope.chufala.model.vo.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 兼容读取原始 Java 终态快照，逐项校验当时的展示数据。 */
class HangzhouReplayTest extends HangzhouFixture {
    @Test
    void replay() throws Exception {
        var request = json.treeToValue(read("request"), UserPlanDTO.class);
        TravelItineraryVO result;
        try (var stream = getClass().getResourceAsStream("/m0/plan.sse")) {
            assertNotNull(stream);
            String data = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("data:")).reduce((a, b) -> b).orElseThrow().substring(5);
            var original = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(data);
            result = json.treeToValue(original, TravelItineraryVO.class);
            assertEquals("9007199254740993", result.getPlanId());
        }
        var expected = read("expected");
        var days = result.getDailySchedules();
        assertEquals(request.getDayNum(), days.size());
        for (int i = 0; i < days.size(); i++) {
            var day = days.get(i);
            assertEquals(expected.get("dates").get(i).asText(), day.getWeatherDate());
            assertEquals(expected.get("weather").get(i).asText(), day.getWeather());
            assertEquals(expected.get("attractions").get(i),
                    json.valueToTree(day.getActivities().stream().map(AttractionInfoVO::getId).toList()));
            var selected = day.getRecommendHotels();
            assertEquals(expected.get("hotels").get(i), json.valueToTree(selected == null ?
                    List.of() : selected.stream().map(h -> h.getId().toString()).toList()));
        }
        assertNotNull(days.get(0).getActivities().get(0).getDrivingTime());
        var summary = result.getBudgetSummary();
        assertEquals(expected.get("total").asDouble(), summary.getTotal());
        assertEquals(expected.get("missing"), json.valueToTree(summary.getMissing()));
        assertEquals(expected.get("roomNights").asInt(), summary.getRoomNights());
        assertEquals(expected.get("hotelAdjusted").asBoolean(), summary.isHotelAdjusted());
        assertEquals(expected.get("overBudget").asDouble(), summary.getOverBudget().doubleValue());
        var amounts = summary.getBreakdown().stream().collect(Collectors.toMap(
                BudgetItemVO::getCategory, BudgetItemVO::getAmount));
        assertEquals(expected.get("amounts").size(), amounts.size());
        amounts.forEach((key, value) -> assertEquals(expected.get("amounts").get(key).asDouble(), value));
    }
}
