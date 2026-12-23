package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hope.chufala.agent.TravelPlanState.Forecast;
import com.hope.chufala.agent.TravelPlanState.Outlook;
import com.hope.chufala.agent.tool.QWeatherClient;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

/** 只缓存有完整日期和气温的和风天气预报，保留实际查询时间及数据归因。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ForecastService {
    public static final String SOURCE = "和风天气";
    private final QWeatherClient client;
    private final ObjectMapper json;
    private final Cache<String, Outlook> cache = Caffeine.newBuilder().maximumSize(1024)
            .expireAfterWrite(Duration.ofMinutes(15)).build();

    public Outlook forecasts(String city) {
        Outlook result = city == null || city.isBlank() ? null : cache.get(city.strip(), this::fetch);
        return result != null ? result : new Outlook(Instant.now().toString(), List.of(), SOURCE, List.of());
    }

    private Outlook fetch(String city) {
        try {
            JsonNode root = json.readTree(client.getWeather(city));
            var forecasts = new TreeMap<String, Forecast>();
            for (var day : root.path("days")) {
                var sky = day.at("/daytime/condition/text").asText("").strip();
                var high = day.path("temperatureMax");
                var low = day.path("temperatureMin");
                if (sky.isEmpty() || !celsius(high) || !celsius(low)
                        || low.path("value").asDouble() > high.path("value").asDouble()) continue;
                try {
                    // localTime=true，直接取当地日历日，不转换为服务器时区。
                    String date = LocalDate.parse(day.path("forecastStartTime").asText().split("T", 2)[0]).toString();
                    forecasts.putIfAbsent(date, new Forecast(date, sky, degrees(high), degrees(low)));
                } catch (DateTimeParseException ignored) {
                    // 单日数据异常不影响其他日期。
                }
            }
            if (forecasts.isEmpty()) {
                log.warn("和风天气无有效逐日预报");
                return null;
            }
            var credits = new LinkedHashSet<String>();
            for (var item : root.at("/metadata/attributions")) {
                if (item.isTextual() && !item.asText().isBlank()) credits.add(item.asText());
            }
            return new Outlook(Instant.now().toString(), List.copyOf(forecasts.values()), SOURCE, List.copyOf(credits));
        } catch (RestClientResponseException ex) {
            log.warn("和风天气查询失败 HTTP {}", ex.getStatusCode().value());
        } catch (Exception ex) {
            // 不记录 URI、凭据、上游原文或异常消息。
            var cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(ex);
            log.warn("和风天气查询失败 reason={}", ex instanceof QWeatherClient.ConfigurationFailure
                    ? ex.getMessage() : cause.getClass().getSimpleName());
        }
        return null;
    }

    private static boolean celsius(JsonNode temperature) {
        return temperature.path("value").isNumber() && "°C".equals(temperature.path("unit").asText());
    }

    private static String degrees(JsonNode temperature) {
        return temperature.path("value").decimalValue().setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    /** 仅返回匹配当前行程日期的预报，不改动已持久化的行程及版本。 */
    public List<DailyScheduleVO> forTrip(TravelItineraryVO trip) {
        if (trip.getStartDate() == null || trip.getDailySchedules() == null) return List.of();
        var start = LocalDate.parse(trip.getStartDate());
        var outlook = forecasts(trip.getDestination());
        return trip.getDailySchedules().stream().map(day -> {
            String date = start.plusDays(day.getDay() - 1L).toString();
            var update = new DailyScheduleVO();
            update.setDay(day.getDay());
            setForecast(update, date, outlook);
            return update;
        }).filter(day -> day.getTemperature() != null).toList();
    }

    static void setForecast(DailyScheduleVO day, String date, Outlook outlook) {
        var forecast = outlook.forecasts().stream().filter(f -> date.equals(f.date())).findFirst().orElse(null);
        day.setWeatherDate(date);
        day.setWeatherQueriedAt(outlook.queriedAt());
        day.setWeatherSource(outlook.source());
        day.setWeatherAttributions(outlook.attributions());
        day.setWeather(forecast == null ? "暂无预报" : forecast.dayweather());
        day.setTemperature(forecast == null ? null : forecast.nighttemp() + "～" + forecast.daytemp() + "℃");
    }
}
