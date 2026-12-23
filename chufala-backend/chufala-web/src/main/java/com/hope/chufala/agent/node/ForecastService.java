package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.tool.MapTools;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** 只消费地图服务返回的有日期的预报，缺失日期不插值。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ForecastService {
    private final MapTools maps;
    private final ObjectMapper json;

    Map<String, JsonNode> query(TravelPlanState state) {
        return forecasts(state.userPlan().getDestination());
    }

    public Map<String, JsonNode> forecasts(String city) {
        var forecasts = new HashMap<String, JsonNode>();
        try {
            String response = maps.getWeather(city).block(Duration.ofSeconds(6));
            if (response != null) {
                JsonNode root = json.readTree(response);
                for (var cast : root.findParents("date")) {
                    if (present(cast, "dayweather") && present(cast, "daytemp") && present(cast, "nighttemp")) {
                        forecasts.putIfAbsent(cast.path("date").asText(), cast);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("天气查询不可用 reason={}", ex.getClass().getSimpleName());
        }
        return forecasts;
    }

    private boolean present(JsonNode forecast, String field) {
        return !forecast.path(field).asText("").isBlank();
    }
}
