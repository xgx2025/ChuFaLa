package com.hope.chufala.agent.tool;

import com.hope.chufala.model.entity.Hotel;
import com.hope.chufala.model.entity.Room;
import com.hope.chufala.service.IHotelService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;


/**
 * 酒店与房型信息查询工具，供智能助手在对话中按需调用。
 *
 * @author 谢光湘
 */
@Component
public class HotelInfoTools {
    @Autowired
    private IHotelService hotelService;

    public record RoomInfo(String id, String name, Long priceCents, String bed, String people) {}
    public record HotelInfo(String id, String name, String address, Integer stars, java.util.List<RoomInfo> rooms) {}

    private RoomInfo room(Room room) {
        return new RoomInfo(room.getId().toString(), room.getName(), AttractionTools.cents(room.getPrice()),
                room.getBed(), room.getPeople());
    }

    @Tool(description = "根据酒店ID查询酒店与房型列表，房价单位分")
    public HotelInfo getHotelRoomsByHotelId(String hotelId) {
        Hotel hotel = hotelService.getHotelDetail(Long.valueOf(hotelId));
        if (hotel == null) return null;
        return new HotelInfo(hotel.getId().toString(), hotel.getName(), hotel.getAddress(), hotel.getStars(),
                hotel.getRoomList() == null ? java.util.List.of() :
                        hotel.getRoomList().stream().limit(50).map(this::room).toList());
    }

    @Tool(description = "根据房型ID查询房型，房价单位分")
    public RoomInfo getRoomInfoByRoomId(String roomId) {
        Room room = hotelService.getRoomInfo(Long.valueOf(roomId));
        return room == null ? null : room(room);
    }

}
