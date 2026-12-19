package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.tool.MapTools;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore.WeatherPreview;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** 只消费地图服务返回的有日期的预报，缺失日期不插值。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WeatherInquiryNode implements NodeAction<TravelPlanState> {
    private final MapTools maps;
    private final ObjectMapper json;
    private final PlanProgressStreamManager progress;

    @Override
    public Map<String, Object> apply(TravelPlanState state) {
        progress.stageStarted(state.taskId(), "logistics", "正在查询高德天气");
        var plan = state.userPlan();
        var itinerary = state.itinerarySkeleton();
        var forecasts = new HashMap<String, JsonNode>();
        String queriedAt = Instant.now().toString();
        try {
            String response = maps.getWeather(plan.getDestination()).block(Duration.ofSeconds(6));
            if (response != null) {
                JsonNode root = json.readTree(response);
                for (var cast : root.findParents("date")) {
                    if (present(cast, "dayweather") && present(cast, "daytemp") && present(cast, "nighttemp")) {
                        forecasts.putIfAbsent(cast.path("date").asText(), cast);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("天气查询不可用 taskId={}, reason={}", state.taskId(), ex.getClass().getSimpleName());
        }
        var preview = new ArrayList<WeatherPreview>();
        for (var day : itinerary.getDailySchedules()) {
            String date = plan.getStartDate().plusDays(day.getDay() - 1).toString();
            day.setWeatherDate(date);
            day.setWeatherQueriedAt(queriedAt);
            day.setWeatherSource("高德地图 MCP");
            JsonNode forecast = forecasts.get(date);
            day.setWeather(forecast == null ? "暂无预报" : forecast.get("dayweather").asText());
            day.setTemperature(forecast == null ? null : forecast.get("nighttemp").asText()
                    + "～" + forecast.get("daytemp").asText() + "℃");
            if (forecast != null) preview.add(new WeatherPreview(day.getDay(), day.getWeather(), day.getTemperature()));
        }
        progress.weatherUpdated(state.taskId(), "天气查询结束，正在计算景点间路程",
                "高德地图 " + queriedAt + "，查到 " + preview.size() + " 天预报", preview);
        return Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary);
    }

    private boolean present(JsonNode forecast, String field) {
        return !forecast.path(field).asText("").isBlank();
    }
}
