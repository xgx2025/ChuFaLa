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
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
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

    @Tool(description = "查询当前用户酒店订单，每页最多5条")
    public OrderPage queryHotelOrderByUserIdPage(
            @ToolParam(required = false, description = "待支付、已支付、已取消或all") String orderStatus,
            @ToolParam(required = false, description = "下单日期") LocalDate bookDate,
            @ToolParam(required = false, description = "上页返回的nextCursor") String cursor, ToolContext context) {
        var page = hotelOrderService.getHotelOrderByUserIdPage(ToolUserContext.getUserId(context), orderStatus, 5, cursor, bookDate);
        return new OrderPage(page.getData().stream().map(OrderSummary::from).toList(), page.getNextCursor());
    }

    @Tool(description = "查询本人酒店订单摘要")
    public OrderSummary queryHotelOrderByOrderId(String orderId, ToolContext context) {
        var order = hotelOrderService.getByOrderIdAndUserId(Long.valueOf(orderId), ToolUserContext.getUserId(context));
        return order == null ? null : OrderSummary.from(order);
    }

    @Tool(description = "使用当前登录用户资料生成酒店报价草稿，不会创建订单，退房日不计费")
    public HotelBookingDraftVO prepareHotelBooking(
            LocalDate checkIn, LocalDate checkOut, int roomCount, String roomTypeId,
            @ToolParam(required = false, description = "预计到店时间，如14:00") String arrivalTime,
            ToolContext context) {
        Long userId = ToolUserContext.getUserId(context);
        User user = userService.getUserById(userId);
        var quote = roomService.calculateRoomTotalPrice(Long.valueOf(roomTypeId), checkIn, checkOut, roomCount);
        var request = new CreateHotelOrderRequest(quote.get("data"), quote.get("signature"),
                user.getUsername(), user.getPhone(), user.getEmail(), arrivalTime, null);
        return hotelOrderService.createChatDraft(request, userId,
                Long.valueOf((String) context.getContext().get("messageId")),
                (String) context.getContext().get("toolCallId"));
    }
}
