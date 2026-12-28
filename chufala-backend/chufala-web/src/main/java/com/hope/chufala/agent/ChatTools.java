package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.*;
import com.hope.chufala.infra.stream.ChatStreamManager;
import lombok.RequiredArgsConstructor;
import com.hope.chufala.security.ToolUserContext;
import com.hope.chufala.model.vo.HotelBookingDraftVO;
import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 按消息创建共享调用预算，只注册助手可用的业务工具。 */
@Component
@RequiredArgsConstructor
public class ChatTools {
    private final ChatStreamManager streams;
    private final OrderTools orders;
    private final AttractionTools attractions;
    private final UserInfoTools users;
    private final HotelInfoTools hotels;
    private final TimeTools time;
    private final LiveTravelTools live;
    @Value("${ai.chat.order-tools-enabled:true}")
    private boolean orderToolsEnabled = true;

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final Set<String> ORDER_TOOLS = Set.of("prepareHotelBooking",
            "queryHotelOrderByUserIdPage", "queryHotelOrderByOrderId");
    private static final JsonNode DEFINITIONS = definitions();

    private static JsonNode definitions() {
        try (var source = ChatTools.class.getResourceAsStream("/chat-tools.json")) {
            return JSON.readTree(source);
        } catch (IOException ex) {
            throw new IllegalStateException("工具定义不可读", ex);
        }
    }

    public record Definition(String name, String description, JsonNode parameters) {}

    public Tool[] forMessage(String messageId) {
        return forMessage(messageId, new AttractionPhotos(""));
    }

    Tool[] forMessage(String messageId, AttractionPhotos photos) {
        var budget = new AtomicInteger(8);
        var result = new ArrayList<Tool>();
        DEFINITIONS.properties().forEach(entry -> {
            String name = entry.getKey();
            if (orderToolsEnabled || !ORDER_TOOLS.contains(name)) {
                var spec = entry.getValue();
                result.add(new Tool(new Definition(name, spec.required("description").asText(),
                        spec.required("parameters").deepCopy()), messageId, budget, photos));
            }
        });
        return result.toArray(Tool[]::new);
    }

    @RequiredArgsConstructor
    public final class Tool {
        private final Definition definition;
        private final String messageId;
        private final AtomicInteger remaining;
        private final AttractionPhotos photos;

        public Definition definition() { return definition; }

        public String call(JsonNode args, ToolUserContext context) {
            Long userId = ToolUserContext.getUserId(context);
            if (!messageId.equals(context.messageId()) || !streams.belongsTo(messageId, userId)
                    || streams.isCancelled(messageId) || System.currentTimeMillis() >= context.deadlineMs()
                    || remaining.decrementAndGet() < 0) throw new IllegalStateException("工具执行已失效");
            String name = definition.name();
            Object result = switch (name) {
                case "findAttractionById" -> photos.observe(attractions.findAttractionById(args.get("id").textValue()));
                case "findAttractionByCity" -> attractions.findAttractionByCity(args.get("city").textValue())
                        .stream().map(photos::observe).toList();
                case "findHotelByAttraction" -> attractions.findHotelByAttraction(args.get("city").textValue());
                case "searchAttractionsByKeyword" -> attractions.searchAttractionsByKeyword(args.get("keyword").textValue())
                        .stream().map(photos::observe).toList();
                case "getCurrentTime" -> time.getCurrentTime();
                case "getCurrentUserNickname" -> users.getCurrentUserNickname(context);
                case "getHotelRoomsByHotelId" -> hotels.getHotelRoomsByHotelId(args.get("hotelId").textValue());
                case "getRoomInfoByRoomId" -> hotels.getRoomInfoByRoomId(args.get("roomId").textValue());
                case "getCityForecast" -> live.getCityForecast(args.get("city").textValue(), context.evidence());
                case "getRoomAvailability" -> live.getRoomAvailability(args.get("roomTypeId").textValue(),
                        date(args, "checkIn"), date(args, "checkOut"));
                case "queryHotelOrderByOrderId" -> orders.queryHotelOrderByOrderId(args.get("orderId").textValue(), context);
                case "queryHotelOrderByUserIdPage" -> orders.queryHotelOrderByUserIdPage(args.path("orderStatus").textValue(),
                        date(args, "bookDate"), args.path("cursor").textValue(), context);
                case "prepareHotelBooking" -> orders.prepareHotelBooking(date(args, "checkIn"), date(args, "checkOut"),
                        args.get("roomCount").intValue(), args.get("roomTypeId").textValue(), args.path("arrivalTime").textValue(), context);
                default -> throw new IllegalArgumentException("未知工具");
            };
            if (streams.isCancelled(messageId) || System.currentTimeMillis() >= context.deadlineMs()
                    || !streams.belongsTo(messageId, userId)) throw new java.util.concurrent.CancellationException();
            try {
                String output = JSON.writeValueAsString(result);
                if ("prepareHotelBooking".equals(name)) {
                    if (!(result instanceof HotelBookingDraftVO card) || card.draftId() == null
                            || card.draftId().isBlank() || card.totalPrice() == null || card.totalPrice().signum() < 0) {
                        throw new IllegalStateException("无效报价");
                    }
                    long cents = card.totalPrice().movePointRight(2).longValueExact();
                    var summary = JSON.writeValueAsString(Map.of("draftId", card.draftId(),
                            "totalPriceCents", cents, "status", "AWAITING_USER_CONFIRMATION"));
                    streams.publish(messageId, "bookingDraft", output);
                    if (context.evidence() != null) context.evidence().observe(name, output);
                    return summary;
                }
                if (context.evidence() != null) context.evidence().observe(name, output);
                return output;
            } catch (IOException ex) {
                throw new IllegalStateException("工具结果无效");
            }
        }
    }

    private static LocalDate date(JsonNode args, String key) {
        return args.hasNonNull(key) ? LocalDate.parse(args.get(key).textValue()) : null;
    }
}
