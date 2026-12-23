package com.hope.chufala.agent.tool;

import com.hope.chufala.model.entity.Attraction;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IHotelService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.util.List;

/** 明确列出可返回的公共资料，金额用整数分。 */
@Component
public class AttractionTools {
    @Resource
    private IAttractionService attractionService;
    @Resource
    private IHotelService hotelService;

    public record Place(String id, String name, String address, String openTime, Long priceCents, String image) {}
    public record Stay(String id, String name, Long priceCents, String rating) {}

    static Long cents(Double amount) {
        return amount == null ? null : java.math.BigDecimal.valueOf(amount).movePointRight(2)
                .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
    }

    private Place place(Attraction row) {
        return new Place(row.getId().toString(), row.getName(), row.getAddress(), row.getOpenTime(),
                cents(row.getAdultTicketPrice()), row.getMainImage());
    }

    public List<Place> findAttractionByCity(String city) {
        return attractionService.queryAttractionByCity(city).stream().limit(50)
                .map(a -> new Place(a.getId(), a.getName(), a.getAddress(), a.getOpenTime(),
                        cents(a.getPrice()), a.getImage())).toList();
    }

    public List<Stay> findHotelByAttraction(String city) {
        return hotelService.findHotelByCity(city).stream().limit(20)
                .map(h -> new Stay(h.getId().toString(), h.getName(), cents(h.getPrice()), h.getRating())).toList();
    }

    public List<Place> searchAttractionsByKeyword(String keyword) {
        return attractionService.searchAttractionsByKeyword(keyword).stream().limit(50).map(this::place).toList();
    }

    public Place findAttractionById(String id) {
        var row = attractionService.getAttractionById(Long.valueOf(id));
        return row == null ? null : place(row);
    }

}
