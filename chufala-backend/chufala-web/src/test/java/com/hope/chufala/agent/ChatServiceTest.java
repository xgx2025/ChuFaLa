package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.*;
import com.hope.chufala.common.exception.ForbiddenException;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.dto.ChatRequest;
import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.service.*;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
            mock(IAttachmentService.class), files, streams);

    @Test
    void planAndIntentDoNotInheritChatPermissions() {
        assertEquals("qwen", ModelPolicy.INTENT);
        assertEquals("deepseek", ModelPolicy.STRUCTURED_PLANNING);
        assertEquals("qwen", policy.chat(7L, "", false));
        assertEquals("qwen", policy.chat(7L, null, false));
        assertThrows(ForbiddenException.class, () -> policy.chat(7L, "deepseek", false));
        assertThrows(ForbiddenException.class, () -> policy.chat(7L, "deepseek", true));
        when(users.isVipUser(7L)).thenReturn(true);
        assertEquals("deepseek", policy.chat(7L, "deepseek", false));
        assertEquals("doubao", policy.chat(7L, "deepseek", true));
        assertThrows(IllegalArgumentException.class, () -> policy.chat(7L, "zhipu", false));
        assertThrows(IllegalStateException.class, () -> new JavaChatEngine(Map.of(), null, null)
                .stream(new ChatEngine.Request(7L, "1", "2", "qwen", "test", List.of())));
    }

    @Test
    void registeredToolsIncludeDraftButCannotConfirmOrPay() {
        var tools = new ChatTools(streams, new OrderTools(), new AttractionTools(),
                new UserInfoTools(), new HotelInfoTools(), new TimeTools());
        var names = Arrays.stream(tools.forMessage("2")).map(t -> t.getToolDefinition().name()).toList();
        assertTrue(names.contains("prepareHotelBooking"));
        assertTrue(names.contains("findAttractionByCity"));
        assertTrue(names.contains("getHotelRoomsByHotelId"));
        assertTrue(names.stream().noneMatch(name -> name.matches("(?i).*(confirm|pay|refund|createOrder|stock).*")));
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
        verify(engine).stream(new ChatEngine.Request(7L, "1", "2", "doubao", "看图", List.of(image)));
        verify(streams, timeout(5000)).release(eq(7L), anyString());
        var order = inOrder(streams, conversations);
        order.verify(streams).publish("2", "delta", "回答");
        order.verify(conversations).updateAssistantMessageContent("2", "回答", true);
        order.verify(streams).publish("2", "complete", "");
    }

    @Test
    void failedSaveCannotAnnounceCompletion() {
        var chat = request();
        doThrow(new IllegalStateException()).when(conversations).updateAssistantMessageContent("2", "回答", true);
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
        verify(conversations, times(1)).updateAssistantMessageContent("2", "回答", true);
        verify(streams, never()).publish(eq("2"), eq("failed"), anyString());
    }
}
