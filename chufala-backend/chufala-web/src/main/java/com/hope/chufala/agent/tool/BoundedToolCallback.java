package com.hope.chufala.agent.tool;

import com.hope.chufala.infra.stream.ChatStreamManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** 按消息共享工具调用次数，报价由服务端直接发给订阅者，不依赖模型转述。 */
@Slf4j
@RequiredArgsConstructor
public class BoundedToolCallback implements ToolCallback {
    private final ToolCallback delegate;
    private final AtomicInteger remaining;
    private final ChatStreamManager stream;
    private final String messageId;

    public static ToolCallback[] wrap(ChatStreamManager stream, String messageId, Object... tools) {
        var budget = new AtomicInteger(8);
        return Arrays.stream(ToolCallbacks.from(tools))
                .map(callback -> new BoundedToolCallback(callback, budget, stream, messageId))
                .toArray(ToolCallback[]::new);
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String input) {
        return call(input, null);
    }

    @Override
    public String call(String input, ToolContext context) {
        Long userId = com.hope.chufala.security.ToolUserContext.getUserId(context);
        if (!stream.belongsTo(messageId, userId)) throw new IllegalStateException("消息已失效");
        var trusted = new java.util.HashMap<>(context.getContext());
        trusted.put("messageId", messageId);
        trusted.putIfAbsent("toolCallId", java.util.UUID.randomUUID().toString());
        long deadline = (long) trusted.getOrDefault("deadlineMs", Long.MAX_VALUE);
        if (System.currentTimeMillis() >= deadline || remaining.decrementAndGet() < 0 || stream.isCancelled(messageId)) {
            throw new IllegalStateException("已取消或超过工具调用次数");
        }
        long start = System.nanoTime();
        String tool = getToolDefinition().name();
        try {
            String output = delegate.call(input, new ToolContext(trusted));
            if (stream.isCancelled(messageId) || System.currentTimeMillis() >= deadline) {
                throw new java.util.concurrent.CancellationException();
            }
            if ("prepareHotelBooking".equals(tool)) stream.publish(messageId, "bookingDraft", output);
            if (trusted.get("evidence") instanceof LiveEvidence evidence) evidence.observe(tool, output);
            return output;
        } finally {
            log.info("聊天工具 messageId={}, tool={}, elapsedMs={}", messageId, tool, (System.nanoTime() - start) / 1_000_000);
        }
    }
}
