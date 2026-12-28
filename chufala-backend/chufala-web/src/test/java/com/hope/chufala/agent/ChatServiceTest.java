package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.*;
import com.hope.chufala.common.exception.ForbiddenException;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.dto.ChatRequest;
import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.service.*;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatServiceTest {
    private final IUserService users = mock(IUserService.class);
    private final ModelPolicy policy = new ModelPolicy(users);
    private final ChatStreamManager streams = mock(ChatStreamManager.class);
    private final IAiConversationService conversations = mock(IAiConversationService.class);
    private final IAiService files = mock(IAiService.class);
    private final ChatEngine engine = mock(ChatEngine.class);
    private final ChatService chats = new ChatService(engine, policy, null, conversations,
            mock(IAttachmentService.class), files, streams, mock(TravelPreferenceService.class));

    @Test
    void modelPermissions() {
        assertEquals("qwen", policy.chat(7L, "", false));
        assertEquals("qwen", policy.chat(7L, null, false));
        assertThrows(ForbiddenException.class, () -> policy.chat(7L, "deepseek", false));
        assertThrows(ForbiddenException.class, () -> policy.chat(7L, "deepseek", true));
        when(users.isVipUser(7L)).thenReturn(true);
        assertEquals("deepseek", policy.chat(7L, "deepseek", false));
        assertEquals("doubao", policy.chat(7L, "deepseek", true));
        assertThrows(IllegalArgumentException.class, () -> policy.chat(7L, "zhipu", false));
        var engine = new PythonChatEngine(null, streams, conversations, null, "", "");
        assertThrows(RuntimeException.class, () -> engine.stream(new ChatEngine.Request(7L, "1", "2",
                "qwen", "test", List.of(), ChatContext.from(List.of(), ""), 0, null)).blockLast());
    }

    @Test
    void registeredToolsIncludeDraftButCannotConfirmOrPay() {
        var tools = new ChatTools(streams, new OrderTools(), new AttractionTools(),
                new UserInfoTools(), new HotelInfoTools(), new TimeTools(), new LiveTravelTools(null, null));
        var names = Arrays.stream(tools.forMessage("2")).map(t -> t.definition().name()).toList();
        assertTrue(names.contains("prepareHotelBooking"));
        assertTrue(names.contains("findAttractionByCity"));
        assertTrue(names.contains("getHotelRoomsByHotelId"));
        assertTrue(names.stream().noneMatch(name -> name.matches("(?i).*(confirm|pay|refund|createOrder|stock).*")));
    }

    @Test
    void onlyCompletePairsEnterWindowAndBoundedSummary() {
        var rows = new java.util.ArrayList<com.hope.chufala.model.entity.AiMessage>();
        for (int index = 0; index < 24; index++) {
            var item = new com.hope.chufala.model.entity.AiMessage();
            item.setRole(index % 2 == 0 ? "user" : "assistant");
            item.setContent("row-" + index + ".");
            item.setGenerationStatus(index == 19 ? "FAILED" : index == 21 ? "CANCELLED"
                    : index == 23 ? "GENERATING" : "COMPLETED");
            rows.add(item);
        }
        var context = ChatContext.from(rows, "旧行程");
        assertEquals(14, context.history().size());
        assertEquals("row-4.", context.history().get(0).content());
        assertEquals("row-17.", context.history().get(13).content());
        assertTrue(context.summary().contains("row-3."));
        assertFalse(context.summary().contains("row-4."));
        assertEquals("旧行程", context.tripContext());
    }

    @Test
    void invalidInputNeverStartsGeneration() {
        var chat = new ChatRequest();
        chat.setMessage("字".repeat(4001));
        assertThrows(IllegalArgumentException.class, () -> chats.chat(7L, chat));
        chat.setMessage("图片");
        for (var ids : List.of(List.of("1", "1"), List.of("1","2","3","4"), List.of("x"))) {
            chat.setFileIds(ids);
            assertThrows(IllegalArgumentException.class, () -> chats.chat(7L, chat));
        }
        verifyNoInteractions(conversations, files, streams, engine);
    }

    @Test
    void orderToolSwitchRemovesBothQueriesAndQuotesFromSharedRegistry() {
        var tools = new ChatTools(streams, new OrderTools(), new AttractionTools(),
                new UserInfoTools(), new HotelInfoTools(), new TimeTools(), new LiveTravelTools(null, null));
        org.springframework.test.util.ReflectionTestUtils.setField(tools, "orderToolsEnabled", false);
        var names = Arrays.stream(tools.forMessage("42")).map(c -> c.definition().name()).toList();
        assertTrue(names.contains("getCityForecast"));
        assertFalse(names.contains("prepareHotelBooking"));
        assertFalse(names.contains("queryHotelOrderByOrderId"));
        assertFalse(names.contains("queryHotelOrderByUserIdPage"));
    }

    @Test
    void draftIsValidatedBeforePublicationAndOnlyCentsReachProvider() throws Exception {
        var orders = mock(OrderTools.class);
        var tools = new ChatTools(streams, orders, null, null, null, null, null);
        var quote = Arrays.stream(tools.forMessage("42")).filter(tool ->
                tool.definition().name().equals("prepareHotelBooking")).findFirst().orElseThrow();
        var evidence = new LiveEvidence("房价多少", false);
        var context = new com.hope.chufala.security.ToolUserContext(7L, "42", "c", Long.MAX_VALUE, evidence);
        when(streams.belongsTo("42", 7L)).thenReturn(true);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var args = json.readTree("""
                {"checkIn":"2030-04-01","checkOut":"2030-04-02","roomCount":1,"roomTypeId":"1"}
                """);
        var card = new com.hope.chufala.model.vo.HotelBookingDraftVO("draft", "2", "1", "大床房",
                java.time.LocalDate.parse("2030-04-01"), java.time.LocalDate.parse("2030-04-02"),
                1, new java.math.BigDecimal("12.34"), Long.MAX_VALUE);
        when(orders.prepareHotelBooking(any(), any(), eq(1), eq("1"), isNull(), eq(context)))
                .thenReturn(null).thenReturn(card);
        assertThrows(IllegalStateException.class, () -> quote.call(args, context));
        verify(streams, never()).publish(any(), any(), any());
        var result = json.readTree(quote.call(args, context));
        assertEquals(1234, result.required("totalPriceCents").intValue());
        assertFalse(result.has("roomType"));
        verify(streams).publish(eq("42"), eq("bookingDraft"), contains("大床房"));
        assertEquals("已核实", evidence.guard(Flux.just("已核实")).blockLast());
    }

    @Test
    void callbackAuthorityAndQuotaAreShared() {
        var tools = new ChatTools(streams, new OrderTools(), new AttractionTools(),
                new UserInfoTools(), new HotelInfoTools(), new TimeTools(), new LiveTravelTools(null, null));
        var callbacks = Arrays.stream(tools.forMessage("42")).collect(java.util.stream.Collectors.toMap(
                cb -> cb.definition().name(), cb -> cb));
        var time = callbacks.get("getCurrentTime");
        var auth = new com.hope.chufala.security.ToolUserContext(7L,"42","c",Long.MAX_VALUE,null);
        assertThrows(RuntimeException.class, () -> time.call(null,null));
        assertThrows(IllegalStateException.class, () -> time.call(null, auth));
        when(streams.belongsTo("42", 7L)).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> time.call(null,
                new com.hope.chufala.security.ToolUserContext(7L,"42","c",1L,null)));
        for (int i = 0; i < 8; i++) assertNotNull(time.call(null, auth));
        assertThrows(IllegalStateException.class, () -> callbacks.get("prepareHotelBooking").call(null, auth));
        verify(streams, never()).publish(any(), any(), any());
    }

    @Test
    void idleAndOverallTimeoutCancelTheSource() {
        var shortWait = java.time.Duration.ofMillis(100);
        var longWait = java.time.Duration.ofSeconds(3);
        for (boolean idle : List.of(true, false)) {
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            var source = idle ? Flux.<String>never()
                    : Flux.interval(java.time.Duration.ofMillis(10)).map(i -> "x");
            var failure = assertThrows(RuntimeException.class, () -> ChatService.limited(
                    source.doOnCancel(() -> cancelled.set(true)),
                    idle ? shortWait : longWait, idle ? longWait : shortWait).blockLast(longWait));
            assertInstanceOf(java.util.concurrent.TimeoutException.class, reactor.core.Exceptions.unwrap(failure));
            assertTrue(cancelled.get());
        }
    }

    @Test
    void explicitCancellationStopsTheModelBeforePublishingTerminal() {
        var chat = request();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        when(engine.stream(any())).thenReturn(Flux.<String>never().doOnCancel(() -> stopped.set(true)));
        when(streams.isCancelled("2")).thenReturn(true);
        chats.chat(7L, chat);
        verify(streams, timeout(5000)).publish(eq("2"), eq("cancelled"), anyString());
        assertTrue(stopped.get());
        verify(conversations).cancelAssistantMessage("2", "");
    }

    @Test
    void stopDuringLastDeltaDoesNotAnnounceCompletion() {
        var chat = request();
        doAnswer(call -> {
            when(streams.isCancelled("2")).thenReturn(true);
            return null;
        }).when(streams).publish("2", "delta", "回答");
        chats.chat(7L, chat);
        verify(streams, timeout(5000)).publish(eq("2"), eq("cancelled"), anyString());
        verify(conversations).cancelAssistantMessage("2", "回答");
        verify(streams, never()).publish(eq("2"), eq("complete"), anyString());
    }

    @Test
    void overlongReplyCannotComplete() {
        var chat = request();
        when(engine.stream(any())).thenReturn(Flux.just("字".repeat(32001)));
        chats.chat(7L, chat);
        verify(streams, timeout(5000)).publish(eq("2"), eq("failed"), anyString());
        verify(streams, never()).publish(eq("2"), eq("complete"), anyString());
    }

    private ChatRequest request() {
        var chat = new ChatRequest();
        chat.setConversationId("1");
        chat.setMessage("看图");
        when(streams.acquire(eq(7L), anyString())).thenReturn(true);
        when(conversations.createAssistantMessageDraft("1")).thenReturn("2");
        when(engine.stream(any())).thenReturn(Flux.just("回答"));
        return chat;
    }

    @Test
    void ownedImagesGoToDoubaoAndSavePrecedesCompletion() {
        var chat = request();
        chat.setFileIds(List.of("5"));
        var image = new UploadedFile();
        when(files.getFilesByIds(List.of("5"), 7L)).thenReturn(List.of(image));
        assertTrue(chats.chat(7L, chat).isPresent());
        verify(engine).stream(argThat(req -> req.userId() == 7L && "doubao".equals(req.model())
                && req.question().equals("看图") && req.files().equals(List.of(image))));
        verify(streams, timeout(5000)).release(eq(7L), anyString());
        var order = inOrder(streams, conversations);
        order.verify(streams).publish("2", "delta", "回答");
        order.verify(conversations).updateAssistantMessageContent("2", "回答", true);
        order.verify(streams).publish("2", "complete", "");
    }

    @Test
    void failedSaveCannotAnnounceCompletion() {
        var chat = request();
        doThrow(new IllegalStateException()).when(conversations)
                .updateAssistantMessageContent("2", "回答\n\n暂时没有匹配到可展示的景点图片。", true);
        chats.chat(7L, chat);
        verify(streams, timeout(5000)).publish(eq("2"), eq("failed"), anyString());
        verify(streams, never()).publish(eq("2"), eq("complete"), anyString());
    }

    @Test
    void failedPublicationDoesNotSaveTwice() {
        var chat = request();
        doThrow(new IllegalStateException()).when(streams).publish("2", "complete", "");
        chats.chat(7L, chat);
        verify(streams, timeout(5000)).release(eq(7L), anyString());
        verify(conversations, times(1)).updateAssistantMessageContent("2", "回答\n\n暂时没有匹配到可展示的景点图片。", true);
        verify(streams).publish("2", "delta", "\n\n暂时没有匹配到可展示的景点图片。");
        verify(streams, never()).publish(eq("2"), eq("failed"), anyString());
    }
}
