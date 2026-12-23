package com.hope.chufala.agent.tool;

import com.hope.chufala.model.dto.CreateHotelOrderRequest;
import com.hope.chufala.model.entity.HotelOrder;
import com.hope.chufala.model.entity.User;
import com.hope.chufala.model.vo.HotelBookingDraftVO;
import com.hope.chufala.security.ToolUserContext;
import com.hope.chufala.service.IHotelOrderService;
import com.hope.chufala.service.IRoomService;
import com.hope.chufala.service.IUserService;
import java.time.LocalDate;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 只开放查询与报价。模型无法调用确认接口。 */
@Component
public class OrderTools {
    @Autowired
    private IHotelOrderService hotelOrderService;
    @Autowired
    private IRoomService roomService;
    @Autowired
    private IUserService userService;

    public record OrderSummary(String orderId, String status, String room, LocalDate checkIn,
                               LocalDate checkOut, Integer count, Long amountCents) {
        static OrderSummary from(HotelOrder order) {
            return new OrderSummary(order.getOrderId().toString(), order.getOrderStatus(), order.getRoomType(),
                    order.getCheckIn(), order.getCheckOut(), order.getRoomCount(), order.getActualPrice() == null ? null : order.getActualPrice().movePointRight(2).longValueExact());
        }
    }

    public record OrderPage(List<OrderSummary> orders, String nextCursor) {}

    public OrderPage queryHotelOrderByUserIdPage(
            String orderStatus,
            LocalDate bookDate,
            String cursor, ToolUserContext context) {
        var page = hotelOrderService.getHotelOrderByUserIdPage(ToolUserContext.getUserId(context), orderStatus, 5, cursor, bookDate);
        return new OrderPage(page.getData().stream().map(OrderSummary::from).toList(), page.getNextCursor());
    }

    public OrderSummary queryHotelOrderByOrderId(String orderId, ToolUserContext context) {
        var order = hotelOrderService.getByOrderIdAndUserId(Long.valueOf(orderId), ToolUserContext.getUserId(context));
        return order == null ? null : OrderSummary.from(order);
    }

    public HotelBookingDraftVO prepareHotelBooking(
            LocalDate checkIn, LocalDate checkOut, int roomCount, String roomTypeId,
            String arrivalTime,
            ToolUserContext context) {
        Long userId = ToolUserContext.getUserId(context);
        User user = userService.getUserById(userId);
        var quote = roomService.calculateRoomTotalPrice(Long.valueOf(roomTypeId), checkIn, checkOut, roomCount);
        var request = new CreateHotelOrderRequest(quote.get("data"), quote.get("signature"),
                user.getUsername(), user.getPhone(), user.getEmail(), arrivalTime, null);
        return hotelOrderService.createChatDraft(request, userId,
                Long.valueOf(context.messageId()),
                context.toolCallId());
    }
}
