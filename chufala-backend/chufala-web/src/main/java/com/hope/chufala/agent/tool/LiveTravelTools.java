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

    public List<Forecast> getCityForecast(String city, LiveEvidence evidence) {
        if (city == null || !city.matches("[\\p{IsHan}·]{2,24}")) {
            throw new IllegalArgumentException("请提供城市名");
        }
        var outlook = weather.forecasts(city);
        var today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var days = outlook.forecasts().stream().limit(7)
                .filter(day -> evidence == null || evidence.acceptsForecast(city, day.date(), today))
                .map(day -> new Forecast(day.date(), day.dayweather(), day.daytemp(), day.nighttemp())).toList();
        if (evidence != null && !days.isEmpty()) evidence.weatherCredits(outlook.attributions());
        return days;
    }

    public Availability getRoomAvailability(String roomTypeId, LocalDate checkIn, LocalDate checkOut) {
        Long id = Long.valueOf(roomTypeId);
        Double price = rooms.selectRoomPrice(id);
        if (price == null) return null;
        return new Availability(rooms.getAvailableStock(id, checkIn, checkOut), AttractionTools.cents(price));
    }
}
