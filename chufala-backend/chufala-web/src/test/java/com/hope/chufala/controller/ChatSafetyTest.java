package com.hope.chufala.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.JavaChatEngine;
import com.hope.chufala.agent.tool.BoundedToolCallback;
import com.hope.chufala.agent.tool.OrderTools;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.mapper.HotelBookingRequestMapper;
import com.hope.chufala.mapper.RoomDailyStockMapper;
import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.model.entity.User;
import com.hope.chufala.model.vo.HotelBookingDraftVO;
import com.hope.chufala.service.IHotelOrderService;
import com.hope.chufala.service.impl.HotelOrderServiceImpl;
import com.hope.chufala.service.IRoomService;
import com.hope.chufala.service.IUserService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.core.io.UrlResource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

class ChatSafetyTest {
    @Test
    void draftIsPublishedFromToolWithoutCreatingOrder() {
        var orders = mock(IHotelOrderService.class);
        var rooms = mock(IRoomService.class);
        var users = mock(IUserService.class);
        var tools = new OrderTools();
        ReflectionTestUtils.setField(tools, "hotelOrderService", orders);
        ReflectionTestUtils.setField(tools, "roomService", rooms);
        ReflectionTestUtils.setField(tools, "userService", users);
        var guest = new User();
        guest.setUsername("测试用户");
        guest.setPhone("13800000000");
        when(users.getUserById(7L)).thenReturn(guest);
        var date = LocalDate.of(2030, 1, 1);
        when(rooms.calculateRoomTotalPrice(8L, date, date.plusDays(1), 1))
                .thenReturn(Map.of("data", "price", "signature", "signature"));
        var summary = new HotelBookingDraftVO("draft-1", "1", "8", "双床",
                date, date.plusDays(1), 1, BigDecimal.TEN, 1000L);
        when(orders.createChatDraft(any(), eq(7L), eq(42L), anyString())).thenReturn(summary);
        var stream = mock(ChatStreamManager.class);
        when(stream.belongsTo("42", 7L)).thenReturn(true);
        var callbacks = BoundedToolCallback.wrap(stream, "42", tools);
        var callback = Arrays.stream(callbacks)
                .filter(t -> t.getToolDefinition().name().equals("prepareHotelBooking")).findFirst().orElseThrow();
        var data = callback.call("""
                {"checkIn":"2030-01-01","checkOut":"2030-01-02","roomCount":1,"roomTypeId":8}
                """, new ToolContext(Map.of("userId", 7L)));
        Assertions.assertTrue(data.contains("draft-1"));
        Assertions.assertTrue(data.contains("2030-01-01"));
        Assertions.assertTrue(data.contains("2030-01-02"));
        Assertions.assertFalse(data.contains("13800000000"));
        verify(stream).publish("42", "bookingDraft", data);
        verify(orders, never()).createHotelOrder(any(), any());
        verify(orders, never()).confirmDraft(any(), any());
        var controller = new HotelOrderController();
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> controller.confirmDraft("draft-1", new HotelOrderController.Confirmation(false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "expired", "replay", "corrupt", "other-owner"})
    void invalidOrFinishedDraftNeverTouchesInventory(String scenario) {
        var service = new HotelOrderServiceImpl();
        var requests = mock(HotelBookingRequestMapper.class);
        var stock = mock(RoomDailyStockMapper.class);
        ReflectionTestUtils.setField(service, "requests", requests);
        ReflectionTestUtils.setField(service, "roomDailyStockMapper", stock);
        ReflectionTestUtils.setField(service, "json", new ObjectMapper());
        var row = new HotelBookingRequestMapper.Booking("hash", "{",
                scenario.equals("expired") ? 0 : Long.MAX_VALUE, scenario.equals("replay") ? "42" : null);
        if (!scenario.equals("missing")) when(requests.lock(7L, "draft")).thenReturn(row);
        Long user = scenario.equals("other-owner") ? 8L : 7L;
        if (scenario.equals("replay")) Assertions.assertEquals("42", service.confirmDraft("draft", user));
        else Assertions.assertThrows(RuntimeException.class, () -> service.confirmDraft("draft", user));
        verifyNoInteractions(stock);
        verify(requests, never()).complete(any(), any(), any());
    }

    @Test
    void chatMultipartLimitDoesNotRaiseAvatarLimit() {
        var uploads = new com.hope.chufala.service.impl.UserServiceImpl();
        var avatar = new org.springframework.mock.web.MockMultipartFile("file", new byte[1024 * 1024 + 1]);
        Assertions.assertThrows(com.hope.chufala.common.exception.user.UploadFailException.class,
                () -> uploads.uploadAvatar(avatar));
    }

    @Test
    void bothImagesUseTheSamePrompt() throws Exception {
        var user = mock(ChatClient.PromptUserSpec.class);
        var png = new UploadedFile();
        var jpg = new UploadedFile();
        png.setFileUrl("https://example.invalid/a.png");
        jpg.setFileUrl("https://example.invalid/b.jpg");
        JavaChatEngine.attachImages(user, List.of(png, jpg));
        verify(user).media(MediaType.IMAGE_PNG, new UrlResource(png.getFileUrl()));
        verify(user).media(MediaType.IMAGE_JPEG, new UrlResource(jpg.getFileUrl()));
    }
}
