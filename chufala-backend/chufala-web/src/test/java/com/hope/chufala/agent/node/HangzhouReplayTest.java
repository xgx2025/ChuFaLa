package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.tool.MapTools;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IHotelService;
import org.bsc.langgraph4j.action.NodeAction;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** 六个 Java 节点使用同一份离线数据，覆盖从原始候选到可展示费用的转换。 */
class HangzhouReplayTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final PlanProgressStreamManager progress = mock(PlanProgressStreamManager.class);
    private final ChatClient model = mock(ChatClient.class, RETURNS_DEEP_STUBS);

    private JsonNode read(String name) throws IOException {
        return json.readTree(getClass().getResource("/m0/" + name + ".json"));
    }

    private <T> void stubResponse(JsonNode raw, Class<T> type) throws Exception {
        var output = json.treeToValue(raw, type);
        when(model.prompt().system(anyString()).user(anyString()).call().responseEntity(type))
                .thenReturn(new ResponseEntity<>(null, output));
    }

    @Test
    void replay() throws Exception {
        var request = json.treeToValue(read("request"), UserPlanDTO.class);
        var candidates = read("candidates");
        var attractions = mock(IAttractionService.class);
        var hotels = mock(IHotelService.class);
        when(attractions.queryAttractionByCity("杭州"))
                .thenReturn(List.of(json.treeToValue(candidates.get("attractions"), AttractionInfoVO[].class)));
        when(hotels.findHotelSimpleByCity("杭州"))
                .thenReturn(List.of(json.treeToValue(candidates.get("hotels"), HotelInfoVO[].class)));
        var maps = mock(MapTools.class);
        when(maps.getWeather("杭州")).thenReturn(Mono.just(read("tools").get("weather").toString()));
        var raw = read("model");
        stubResponse(raw.get("itinerary"), PlanItineraryNode.PlanVo.class);
        stubResponse(raw.get("hotels"), RecommendHotelNode.HotelList.class);
        stubResponse(raw.get("budget"), CalculateBudgetNode.TravelBudget.class);

        var fetch = new FetchCandidatesNode();
        setField(fetch, "attractionService", attractions);
        setField(fetch, "hotelService", hotels);
        var routes = new PlanItineraryNode();
        var weather = new WeatherInquiryNode(maps, json, progress);
        var distances = new DistanceCalculationNode();
        var stays = new RecommendHotelNode();
        var costs = new CalculateBudgetNode();
        for (var node : List.of(fetch, routes, distances, stays, costs)) {
            setField(node, "planProgressStreamManager", progress);
        }
        for (var node : List.of(routes, stays, costs)) setField(node, "chatClient", model);
        var input = new HashMap<String, Object>();
        input.put(TravelPlanState.TASK_ID, "hangzhou");
        input.put(TravelPlanState.USER_PLAN, request);
        for (NodeAction<TravelPlanState> step : List.of(fetch, routes, weather, distances, stays, costs)) {
            input.putAll(step.apply(new TravelPlanState(input)));
        }
        var result = new TravelPlanState(input).itinerarySkeleton();
        // 只固定生成的主键和查询时间，其他字段来自节点和历史服务。
        var mapper = mock(PlanHistoryMapper.class);
        when(mapper.insert(any(PlanHistory.class))).thenAnswer(call -> {
            call.<PlanHistory>getArgument(0).setId(9007199254740993L);
            return 1;
        });
        var history = new PlanHistoryServiceImpl();
        setField(history, "planHistoryMapper", mapper);
        var saved = history.addHistory("hangzhou", 17L, LocalDateTime.of(2030, 3, 31, 9, 0),
                request, new TravelPlanState(input).masterPlan(), result);
        saved.getDailySchedules().forEach(day -> day.setWeatherQueriedAt("2030-03-31T01:00:00Z"));
        try (var stream = getClass().getResourceAsStream("/m0/plan.sse")) {
            assertNotNull(stream);
            String data = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("data:")).reduce((a, b) -> b).orElseThrow().substring(5);
            assertEquals(json.readTree(data), json.readTree(json.writeValueAsBytes(saved)));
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
