package com.hope.chufala.agent.node;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;

/** 只记录提供方返回的用量，不保存提示词和原始回复。 */
@Slf4j
final class PlanModelUsage {
    private PlanModelUsage() {}

    static <T> T read(ChatClient.CallResponseSpec call, Class<T> type, String taskId) {
        var result = call.responseEntity(type);
        if (result == null) return null;
        var metadata = result.response() == null ? null : result.response().getMetadata();
        if (metadata != null && metadata.getUsage() != null) {
            var usage = metadata.getUsage();
            log.info("plan_model taskId={} node={} model={} promptVersion=2 inputTokens={} outputTokens={}",
                    taskId, type.getSimpleName(), metadata.getModel(), usage.getPromptTokens(), usage.getCompletionTokens());
        }
        return result.entity();
    }
}
