package com.hope.chufala.agent.node;

import com.hope.chufala.agent.ModelPolicy;
import com.hope.chufala.agent.ModelTrace;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;

/** 只记录提供方返回的用量，不保存提示词和原始回复。 */
@Slf4j
final class PlanModelUsage {
    private PlanModelUsage() {}

    static <T> T read(ChatClient.CallResponseSpec call, Class<T> type, String taskId) {
        var trace = new ModelTrace(ModelPolicy.STRUCTURED_PLANNING);
        try {
            var result = call.responseEntity(type);
            if (result != null) trace.observe(result.response());
            if (result == null || result.entity() == null) {
                trace.emptyResponse();
                return null;
            }
            return result.entity();
        } catch (RuntimeException ex) {
            trace.failed(ex);
            // 图执行器会输出异常链，不能保留含有原始请求或响应的 SDK 异常。
            throw new IllegalStateException("规划模型调用或解析失败");
        } finally {
            log.info("plan_model taskId={} node={} model={} promptVersion=2 inputTokens={} outputTokens={} elapsedMs={} failure={}",
                    taskId, type.getSimpleName(), trace.model(), trace.input(), trace.output(),
                    trace.elapsed(), trace.failure());
        }
    }
}
