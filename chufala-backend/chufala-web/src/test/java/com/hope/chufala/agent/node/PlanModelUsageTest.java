package com.hope.chufala.agent.node;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class PlanModelUsageTest {
    private final ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);

    @Test
    void recordsOnlyModelMetadata(CapturedOutput output) {
        var response = mock(ChatResponse.class, RETURNS_DEEP_STUBS);
        when(response.getMetadata().getModel()).thenReturn("deepseek-flash");
        var usage = response.getMetadata().getUsage();
        when(usage.getTotalTokens()).thenReturn(150);
        when(usage.getPromptTokens()).thenReturn(100);
        when(usage.getCompletionTokens()).thenReturn(50);
        when(call.responseEntity(String.class)).thenReturn(new ResponseEntity<>(response, "private-reply"));
        assertEquals("private-reply", PlanModelUsage.read(call, String.class, "task-1"));
        assertTrue(output.getAll().contains("taskId=task-1 node=String model=deepseek-flash promptVersion=2 "
                + "inputTokens=100 outputTokens=50 elapsedMs="));
        assertFalse(output.getAll().contains("private-reply"));
    }

    @Test
    void sdkFailureCannotLeakThroughGraphExceptionChain(CapturedOutput output) {
        String secret = "private-question fake-key signed-quote https://example.invalid/image 13800000000";
        when(call.responseEntity(String.class)).thenThrow(new IllegalArgumentException(secret));
        var error = assertThrows(IllegalStateException.class,
                () -> PlanModelUsage.read(call, String.class, "task-2"));
        assertNull(error.getCause());
        assertTrue(output.getAll().contains("failure=IllegalArgumentException"));
        for (String part : secret.split(" ")) {
            assertFalse(error.getMessage().contains(part));
            assertFalse(output.getAll().contains(part));
        }
    }
}
