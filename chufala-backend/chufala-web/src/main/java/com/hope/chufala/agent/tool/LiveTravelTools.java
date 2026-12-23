package com.hope.chufala.agent.tool;

import com.hope.chufala.agent.node.ForecastService;
import com.hope.chufala.service.IRoomService;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 仅向聊天暴露天气和余房读操作，不注册整套地图工具。 */
@Component
@RequiredArgsConstructor
public class LiveTravelTools {
    private final ForecastService weather;
    private final IRoomService rooms;

    public record Forecast(String date, String daytime, String high, String low) {}
    public record Availability(int availableRooms, Long nightlyPriceCents) {}

    public List<Forecast> getCityForecast(String city) {
        if (city == null || !city.matches("[\\p{IsHan}·]{2,24}")) {
            throw new IllegalArgumentException("请提供城市名");
        }
        return weather.forecasts(city).entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .limit(7).map(entry -> {
                    var day = entry.getValue();
                    return new Forecast(entry.getKey(), day.path("dayweather").asText(),
                            day.path("daytemp").asText(), day.path("nighttemp").asText());
                }).toList();
    }

    public Availability getRoomAvailability(String roomTypeId, LocalDate checkIn, LocalDate checkOut) {
        Long id = Long.valueOf(roomTypeId);
        Double price = rooms.selectRoomPrice(id);
        if (price == null) return null;
        return new Availability(rooms.getAvailableStock(id, checkIn, checkOut), AttractionTools.cents(price));
    }
}
