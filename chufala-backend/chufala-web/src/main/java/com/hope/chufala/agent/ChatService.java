package com.hope.chufala.agent;

import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.dto.ChatRequest;
import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.service.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 管理单次对话的权限、消息和流生命周期。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {
    private final ChatEngine engine;
    private final ModelPolicy policy;
    private final IPlanHistoryService planHistoryService;
    private final IAiConversationService aiConversationService;
    private final IAttachmentService attachmentService;
    private final IAiService aiService;
    private final ChatStreamManager chatStreamManager;

    public record Session(String conversationId, String messageId, SseEmitter emitter) {}

    public Optional<Session> chat(Long userId, ChatRequest chatRequest) {
        String conversationId = chatRequest.getConversationId();
        String message = chatRequest.getMessage();
        String planId = chatRequest.getPlanId();
        List<String> fileIds = chatRequest.getFileIds();
        if (message == null || message.isBlank() || message.length() > 4000
                || fileIds != null && (fileIds.size() > 3 || fileIds.stream().distinct().count() != fileIds.size()
                || fileIds.stream().anyMatch(id -> id == null || !id.matches("[0-9]{1,19}")))) {
            throw new IllegalArgumentException("提问限1至4000字，最多附3张不同图片");
        }
        if (conversationId != null && !conversationId.isEmpty() && !conversationId.matches("[0-9]{1,19}")
                || planId != null && !planId.isEmpty() && !planId.matches("[0-9]{1,19}")) {
            throw new IllegalArgumentException("会话或行程编号无效");
        }
        String finalMessage = message;
        if (planId != null && !planId.isEmpty()) {
            // 如果有 planId，说明是和行程规划相关的聊天
            String plan = planHistoryService.getPlanContentById(Long.valueOf(planId), userId);
            finalMessage = "本轮只参考以下选中的行程。回答费用问题时说明缺项，酒店推荐不代表预订。\n"
                    + plan + "\n基于以上行程规划，" + message;
        }
        String model = policy.chat(userId, chatRequest.getModel(), fileIds != null && !fileIds.isEmpty());
        String token = UUID.randomUUID().toString();
        if (!chatStreamManager.acquire(userId, token)) return Optional.empty();
        try {
            return Optional.of(startChat(userId, token, model, conversationId, fileIds, message, finalMessage));
        } catch (RuntimeException ex) {
            chatStreamManager.release(userId, token);
            throw ex;
        }
    }

    private Session startChat(Long userId, String token, String model, String conversationId,
                              List<String> fileIds, String message, String finalMessage) {
        List<UploadedFile> files = fileIds == null || fileIds.isEmpty() ? List.of() : aiService.getFilesByIds(fileIds, userId);
        Long messageId;
        if (conversationId == null || conversationId.isEmpty()) {
            //创建会话，并保存第一条用户消息
            Map<String, Long> result = aiConversationService.createConversationAndSaveFirstMessage(userId, message);
            conversationId = String.valueOf(result.get("conversationId"));
            messageId = result.get("messageId");
        } else {
            //已有会话ID，直接保存用户消息
            aiConversationService.requireConversationOwner(Long.valueOf(conversationId), userId);
            messageId = aiConversationService.saveMessage(conversationId, "user", message);
        }

        for (var file : files) attachmentService.saveAttachmentInfo(messageId, file);
        String assistantMessageId = aiConversationService.createAssistantMessageDraft(conversationId);
        SseEmitter emitter;
        Flux<String> output;
        try {
            output = engine.stream(new ChatEngine.Request(userId, conversationId, assistantMessageId,
                    model, finalMessage, files));
            chatStreamManager.create(assistantMessageId, userId, conversationId);
            emitter = chatStreamManager.subscribe(assistantMessageId, null);
        } catch (RuntimeException ex) {
            aiConversationService.updateAssistantMessageContent(assistantMessageId, "", false);
            throw ex;
        }
        publish(userId, token, assistantMessageId, output);
        return new Session(conversationId, assistantMessageId, emitter);
    }

    private void publish(Long userId, String token, String assistantMessageId, Flux<String> output) {
        StringBuilder contentBuilder = new StringBuilder();
        long startedAt = System.currentTimeMillis();
        AtomicBoolean firstOutput = new AtomicBoolean(true);
        var stop = Flux.interval(Duration.ofSeconds(1)).publishOn(Schedulers.boundedElastic())
                .filter(tick -> chatStreamManager.isCancelled(assistantMessageId))
                .next().flatMap(tick -> Mono.error(new CancellationException()));
        output
                .timeout(Duration.ofSeconds(60))
                .takeUntilOther(stop)
                .takeUntilOther(Mono.delay(Duration.ofMinutes(5))
                        .flatMap(tick -> Mono.error(new TimeoutException())))
                .bufferTimeout(32, Duration.ofMillis(80))
                .map(chunks -> String.join("", chunks))
                .filter(content -> !content.isEmpty())
                .subscribeOn(Schedulers.boundedElastic())
                // bufferTimeout emits on a timer worker. Redis and MySQL are blocking I/O.
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(content -> {
                    if (contentBuilder.length() + content.length() > 32000) throw new IllegalStateException("回复超长");
                    if (firstOutput.compareAndSet(true, false)) {
                        log.info("聊天首段输出 messageId={}, elapsedMs={}",
                                assistantMessageId, System.currentTimeMillis() - startedAt);
                    }
                    contentBuilder.append(content);
                    chatStreamManager.publish(assistantMessageId, "delta", content);
                })
                .doFinally(signal -> chatStreamManager.release(userId, token))
                .subscribe(ignored -> {}, error -> {
                    boolean cancelled = error instanceof CancellationException;
                    log.warn("聊天结束 messageId={}, elapsedMs={}, reason={}",
                            assistantMessageId, System.currentTimeMillis() - startedAt, error.getClass().getSimpleName());
                    try {
                        if (cancelled) aiConversationService.cancelAssistantMessage(assistantMessageId, contentBuilder.toString());
                        else aiConversationService.updateAssistantMessageContent(assistantMessageId, contentBuilder.toString(), false);
                    } catch (RuntimeException saveError) {
                        log.error("保存聊天部分回复失败，messageId={}", assistantMessageId);
                    }
                    try {
                        chatStreamManager.publish(assistantMessageId, cancelled ? "cancelled" : "failed",
                                cancelled ? "已取消回复" : "回复中断，请稍后重试");
                    } catch (RuntimeException publishError) {
                        log.error("发布聊天失败事件失败，messageId={}", assistantMessageId);
                    }
                }, () -> {
                    log.info("聊天生成完成 messageId={}, elapsedMs={}",
                            assistantMessageId, System.currentTimeMillis() - startedAt);
                    try {
                        aiConversationService.updateAssistantMessageContent(assistantMessageId,
                                contentBuilder.toString(), true);
                    } catch (RuntimeException e) {
                        log.error("保存聊天回复失败，messageId={}", assistantMessageId);
                        try {
                            chatStreamManager.publish(assistantMessageId, "failed", "保存回复失败，请稍后重试");
                        } catch (RuntimeException publishError) {
                            log.error("发布聊天失败事件失败，messageId={}", assistantMessageId);
                        }
                        return;
                    }
                    try {
                        chatStreamManager.publish(assistantMessageId, "complete", "");
                    } catch (RuntimeException publishError) {
                        log.error("发布聊天完成事件失败，messageId={}", assistantMessageId);
                    }
                });
    }
}
