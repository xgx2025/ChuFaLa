package com.hope.chufala.agent;

import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.agent.node.TripAdjustments;
import java.util.List;
import reactor.core.publisher.Flux;

/** 只负责生成本轮回复。消息归属、持久化、取消和 SSE 由聊天服务管理。 */
public interface ChatEngine {
    record Request(Long userId, String conversationId, String messageId, String model,
                   String question, List<UploadedFile> files, ChatContext context, long deadlineMs,
                   TripAdjustments.Selection selection, AttractionPhotos photos) {
        public Request(Long userId, String conversationId, String messageId, String model, String question,
                       List<UploadedFile> files, ChatContext context, long deadlineMs, TripAdjustments.Selection selection) {
            this(userId, conversationId, messageId, model, question, files, context, deadlineMs, selection,
                    new AttractionPhotos(question, context.history()));
        }
    }

    Flux<String> stream(Request request);
}
