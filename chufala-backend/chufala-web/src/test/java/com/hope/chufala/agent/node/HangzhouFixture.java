package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.tool.MapTools;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IHotelService;
import org.bsc.langgraph4j.action.NodeAction;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** 六个 Java 节点使用同一份离线数据，覆盖从原始候选到可展示费用的转换。 */
class HangzhouFixture {
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final ChatClient model = mock(ChatClient.class, RETURNS_DEEP_STUBS);

    JsonNode read(String name) throws IOException {
        return json.readTree(getClass().getResource("/m0/" + name + ".json"));
    }

    private <T> void stubResponse(JsonNode raw, Class<T> type) throws Exception {
        var output = json.treeToValue(raw, type);
        when(model.prompt().system(anyString()).user(anyString()).call().responseEntity(type))
                .thenReturn(new ResponseEntity<>(null, output));
    }

    final PlanHistoryMapper mapper = mock(PlanHistoryMapper.class);
    final PlanHistoryServiceImpl history = new PlanHistoryServiceImpl();

    List<NodeAction<TravelPlanState>> nodes(AttractionSelector selector, PlanProgressStreamManager progress)
            throws Exception {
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
        var routes = new PlanItineraryNode(selector, progress);
        var weather = new WeatherInquiryNode(maps, json, progress);
        var distances = new DistanceCalculationNode();
        var stays = new RecommendHotelNode();
        var costs = new CalculateBudgetNode();
        for (var node : List.of(fetch, distances, stays, costs)) {
            setField(node, "planProgressStreamManager", progress);
        }
        for (var node : List.of(stays, costs)) setField(node, "chatClient", model);
        when(mapper.insert(any(PlanHistory.class))).thenAnswer(call -> {
            call.<PlanHistory>getArgument(0).setId(9007199254740993L);
            return 1;
        });
        setField(history, "planHistoryMapper", mapper);
        return List.of(fetch, routes, weather, distances, stays, costs);
    }
}
