package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.dto.UserPlanDTO;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import com.hope.chufala.model.vo.*;
import org.bsc.langgraph4j.action.NodeAction;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 六个 Java 节点使用同一份离线数据，覆盖从原始候选到可展示费用的转换。 */
class HangzhouReplayTest extends HangzhouFixture {
    @Test
    void replay() throws Exception {
        var request = json.treeToValue(read("request"), UserPlanDTO.class);
        var input = new HashMap<String, Object>();
        input.put(TravelPlanState.TASK_ID, "hangzhou");
        input.put(TravelPlanState.USER_PLAN, request);
        for (NodeAction<TravelPlanState> step : nodes(new JavaAttractionSelector(model))) {
            input.putAll(step.apply(new TravelPlanState(input)));
        }
        var result = new TravelPlanState(input).itinerarySkeleton();
        // 只固定生成的主键和查询时间，其他字段来自节点和历史服务。
        var saved = history.addHistory("hangzhou", 17L, LocalDateTime.of(2030, 3, 31, 9, 0),
                request, new TravelPlanState(input).masterPlan(), result);
        saved.getDailySchedules().forEach(day -> day.setWeatherQueriedAt("2030-03-31T01:00:00Z"));
        try (var stream = getClass().getResourceAsStream("/m0/plan.sse")) {
            assertNotNull(stream);
            String data = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("data:")).reduce((a, b) -> b).orElseThrow().substring(5);
            var original = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(data);
            assertEquals(original.put("version",1), json.readTree(json.writeValueAsBytes(saved)));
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
