package com.hope.chufala.agent;

import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.agent.node.TripAdjustments;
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
import reactor.core.publisher.Signal;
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
    private final TravelPreferenceService preferences;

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
        var locked = chatRequest.getLockedIds();
        if (locked != null && (locked.size() > 84 || locked.stream().anyMatch(i -> i == null || !i.matches("[0-9]{1,19}"))))
            throw new IllegalArgumentException("请核对锁定景点");
        var selection = new TripAdjustments.Selection(planId, chatRequest.getBaseVersion(), locked);
        String tripContext = "";
        if (planId != null && !planId.isEmpty()) {
            // 如果有 planId，说明是和行程规划相关的聊天
            String plan = planHistoryService.getPlanContentById(Long.valueOf(planId), userId, message);
            tripContext = "本轮只参考以下选中的行程。回答费用问题时说明缺项，酒店推荐不代表预订。\n"
                    + plan + "\n未保存的偏好和房间数按未知处理，必要时追问。本轮问题：";
        }
        String model = policy.chat(userId, chatRequest.getModel(), fileIds != null && !fileIds.isEmpty());
        String token = UUID.randomUUID().toString();
        if (!chatStreamManager.acquire(userId, token)) return Optional.empty();
        try {
            return Optional.of(startChat(userId, token, model, conversationId, fileIds, message, tripContext, selection));
        } catch (RuntimeException ex) {
            chatStreamManager.release(userId, token);
            throw ex;
        }
    }

    private Session startChat(Long userId, String token, String model, String conversationId,
                              List<String> fileIds, String message, String tripContext,
                              TripAdjustments.Selection selection) {
        List<UploadedFile> files = fileIds == null || fileIds.isEmpty() ? List.of() : aiService.getFilesByIds(fileIds, userId);
        if (files.isEmpty() && tripContext.isEmpty() && TravelPreferenceService.requestsPreferences(message)) {
            tripContext = preferences.recommendationContext(userId);
        }
        ChatContext context = ChatContext.from(List.of(), tripContext);
        Long messageId;
        if (conversationId == null || conversationId.isEmpty()) {
            //创建会话，并保存第一条用户消息
            Map<String, Long> result = aiConversationService.createConversationAndSaveFirstMessage(userId, message);
            conversationId = String.valueOf(result.get("conversationId"));
            messageId = result.get("messageId");
        } else {
            //已有会话ID，直接保存用户消息
            context = ChatContext.from(aiConversationService.recent(Long.valueOf(conversationId), userId), tripContext);
            messageId = aiConversationService.saveMessage(conversationId, "user", message);
        }

        for (var file : files) attachmentService.saveAttachmentInfo(messageId, file);
        String assistantMessageId = aiConversationService.createAssistantMessageDraft(conversationId);
        AiEvents.record("accepted", "chat", assistantMessageId, 1, "route", model);
        SseEmitter emitter;
        Flux<String> output;
        var request = new ChatEngine.Request(userId, conversationId, assistantMessageId,
                model, message, files, context, System.currentTimeMillis() + 300_000, selection);
        try {
            output = engine.stream(request);
            chatStreamManager.create(assistantMessageId, userId, conversationId);
            emitter = chatStreamManager.subscribe(assistantMessageId, null);
        } catch (RuntimeException ex) {
            AiEvents.record("terminal", "chat", assistantMessageId, 1, "status", "failed", "stage", "start");
            aiConversationService.updateAssistantMessageContent(assistantMessageId, "", false);
            throw ex;
        }
        publish(userId, token, request, output);
        return new Session(conversationId, assistantMessageId, emitter);
    }

    private static List<Signal<String>> combine(List<Signal<String>> signals) {
        var result = new java.util.ArrayList<Signal<String>>(2);
        var batch = new StringBuilder();
        for (var signal : signals) {
            if (signal.isOnNext()) batch.append(signal.get());
        }
        if (!batch.isEmpty()) result.add(Signal.next(batch.toString()));
        var last = signals.get(signals.size() - 1);
        if (!last.isOnNext()) result.add(last);
        return result;
    }

    static Flux<String> limited(Flux<String> output, Duration idle, Duration total) {
        return interruptOn(output.timeout(idle), Mono.delay(total).map(tick -> new TimeoutException()));
    }

    // takeUntilOther cancels upstream on a value. Sending an error on the other
    // publisher can terminate the subscriber while leaving the model running.
    private static Flux<String> interruptOn(Flux<String> output, Mono<Throwable> stop) {
        return Flux.defer(() -> {
            var reason = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            return output.takeUntilOther(stop.onErrorResume(Mono::just).doOnNext(reason::set))
                    .concatWith(Mono.defer(() -> reason.get() == null ? Mono.empty() : Mono.error(reason.get())));
        });
    }

    private AttractionPhotos.Gallery saveAnswer(ChatEngine.Request request, String answer) {
        var gallery = request.photos().gallery(answer);
        if (!gallery.photos().isEmpty()) {
            try {
                aiConversationService.completeWithPhotos(request.messageId(), answer + gallery.suffix(), gallery.photos());
                return gallery;
            } catch (RuntimeException unavailable) {
                // 配图与终态的事务已回滚，按原来的生成中条件保存文字，不能覆盖已结束的消息。
                log.warn("保存配图失败，改为文字回复，messageId={}", request.messageId());
                gallery = new AttractionPhotos.Gallery(List.of(), answer.length() < 31980 ? "\n\n图片暂不可用。" : "");
            }
        } else if (!request.files().isEmpty()) {
            gallery = new AttractionPhotos.Gallery(List.of(), "");
        }
        aiConversationService.updateAssistantMessageContent(request.messageId(), answer + gallery.suffix(), true);
        return gallery;
    }

    private void publish(Long userId, String token, ChatEngine.Request request, Flux<String> output) {
        String assistantMessageId = request.messageId();
        StringBuilder contentBuilder = new StringBuilder();
        long startedAt = System.currentTimeMillis();
        AtomicBoolean firstOutput = new AtomicBoolean(true);
        Mono<Throwable> stop = Flux.interval(Duration.ofSeconds(1)).publishOn(Schedulers.boundedElastic())
                .filter(tick -> chatStreamManager.isCancelled(assistantMessageId))
                .next().map(tick -> new CancellationException());
        interruptOn(limited(output, Duration.ofSeconds(60), Duration.ofMinutes(5)), stop)
                // Materialize errors so an immediate failure cannot drop the last buffered delta.
                .materialize()
                .bufferTimeout(32, Duration.ofMillis(80))
                .concatMapIterable(ChatService::combine)
                .subscribeOn(Schedulers.boundedElastic())
                // bufferTimeout emits on a timer worker. Redis and MySQL are blocking I/O.
                .publishOn(Schedulers.boundedElastic())
                .<String>dematerialize()
                .doOnNext(content -> {
                    if (contentBuilder.length() + content.length() > 32000) throw new IllegalStateException("回复超长");
                    if (firstOutput.compareAndSet(true, false)) {
                        AiEvents.record("first", "chat", assistantMessageId, 0,
                                "elapsedMs", System.currentTimeMillis() - startedAt);
                        log.info("聊天首段输出 messageId={}, elapsedMs={}",
                                assistantMessageId, System.currentTimeMillis() - startedAt);
                    }
                    contentBuilder.append(content);
                    aiConversationService.savePartial(assistantMessageId, contentBuilder.toString());
                    chatStreamManager.publish(assistantMessageId, "delta", content);
                })
                // 最后一批文字仍在排队时也可能收到停止请求，不能只依赖每秒一次的轮询。
                .doOnComplete(() -> {
                    if (chatStreamManager.isCancelled(assistantMessageId)) throw new CancellationException();
                })
                .doFinally(signal -> chatStreamManager.release(userId, token))
                .subscribe(ignored -> {}, error -> {
                    boolean cancelled = error instanceof CancellationException;
                    log.warn("聊天结束 messageId={}, elapsedMs={}, reason={}",
                            assistantMessageId, System.currentTimeMillis() - startedAt, error.getClass().getSimpleName());
                    try {
                        if (cancelled) aiConversationService.cancelAssistantMessage(assistantMessageId, contentBuilder.toString());
                        else aiConversationService.updateAssistantMessageContent(assistantMessageId, contentBuilder.toString(), false);
                        AiEvents.record("terminal", "chat", assistantMessageId, 0,
                                "status", cancelled ? "cancelled" : "failed", "reason", error.getClass().getSimpleName(),
                                "elapsedMs", System.currentTimeMillis() - startedAt);
                    } catch (RuntimeException saveError) {
                        AiEvents.record("save_error", "chat", assistantMessageId, 0);
                        log.error("保存聊天部分回复失败，messageId={}", assistantMessageId);
                    }
                    try {
                        chatStreamManager.publish(assistantMessageId, cancelled ? "cancelled" : "failed",
                                cancelled ? "已取消回复" : "回复中断，请稍后重试");
                    } catch (RuntimeException publishError) {
                        log.error("发布聊天失败事件失败，messageId={}", assistantMessageId);
                    }
                }, () -> {
                    AttractionPhotos.Gallery selected;
                    try {
                        selected = saveAnswer(request, contentBuilder.toString());
                    } catch (RuntimeException e) {
                        AiEvents.record("save_error", "chat", assistantMessageId, 0);
                        log.error("保存聊天回复失败，messageId={}", assistantMessageId);
                        try {
                            chatStreamManager.publish(assistantMessageId, "failed", "保存回复失败，请稍后重试");
                        } catch (RuntimeException publishError) {
                            log.error("发布聊天失败事件失败，messageId={}", assistantMessageId);
                        }
                        return;
                    }
                    AiEvents.record("terminal", "chat", assistantMessageId, 0,
                            "status", "complete", "elapsedMs", System.currentTimeMillis() - startedAt);
                    log.info("聊天生成完成 messageId={}, elapsedMs={}",
                            assistantMessageId, System.currentTimeMillis() - startedAt);
                    try {
                        if (!selected.suffix().isEmpty()) chatStreamManager.publish(assistantMessageId, "delta", selected.suffix());
                        if (selected.photos().isEmpty()) chatStreamManager.publish(assistantMessageId, "complete", "");
                        else chatStreamManager.completeWithPhotos(request.conversationId(), assistantMessageId, selected.photos());
                    } catch (RuntimeException publishError) {
                        log.error("发布聊天完成事件失败，messageId={}", assistantMessageId);
                    }
                });
    }
}
