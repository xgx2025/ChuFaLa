package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.LiveEvidence;

import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.agent.node.TripAdjustments;
import com.hope.chufala.agent.node.PlanConstraintException;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.service.IAiConversationService;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Python chooses a tool on the authenticated response stream. No inbound tool endpoint or user token. */
@Slf4j
@Component
@Primary
public class PythonChatEngine implements ChatEngine {
    private final JavaChatEngine java;
    private final ChatTools tools;
    private final ChatStreamManager streams;
    private final IAiConversationService conversations;
    private final ObjectMapper json;
    private final WebClient client;
    private final EngineRollout rollout;
    @Autowired
    private TripAdjustments adjustments;

    public PythonChatEngine(JavaChatEngine java, ChatTools tools, ChatStreamManager streams,
                            IAiConversationService conversations, ObjectMapper json,
                            @Value("${ai.internal.url:http://127.0.0.1:8010}") String url,
                            @Value("${ai.internal.token:}") String token,
                            @Value("${ai.chat.engine:java}") String engine,
                            @Value("${ai.chat.percent:100}") int percent,
                            @Value("${ai.chat.users:}") String users) {
        this.java = java;
        this.tools = tools;
        this.streams = streams;
        this.conversations = conversations;
        this.json = json;
        rollout = new EngineRollout(engine, percent, users, token);
        log.info("chat_config engine={} {}", engine, rollout);
        this.client = WebClient.builder().baseUrl(url + "/internal/v1/chat")
                .clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()))
                .defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    @Override
    public Flux<String> stream(Request request) {
        boolean python = rollout.python(request.userId());
        log.info("chat_route messageId={} engine={} model={}", request.messageId(),
                python ? "python" : "java", request.model());
        if (!python) return java.stream(request);
        // Explicit, narrowly scoped command. Arbitrary model text cannot publish a proposal.
        if (request.files().isEmpty() && request.question().matches(
                "(?s).*第[二2]天(?:会|有|可能|预计|要)?(?:下|有)?(?:小|大|暴|中)?雨[，, 。]*只(?:换|改|替换|更换)(?:掉)?上午(?:的)?(?:室外|户外)(?:的)?景点[。！!？? ]*")) {
            return Mono.fromCallable(() -> {
                try {
                    var card = adjustments.propose(request.userId(),Long.parseLong(request.messageId()),request.selection());
                    if (streams.isCancelled(request.messageId())) throw new CancellationException();
                    streams.publish(request.messageId(),"tripProposal",json.writeValueAsString(card));
                    return "我按你说的雨天情况拟了第二天上午的替换方案。请核对差异，确认前不会改变行程。";
                } catch (PlanConstraintException reason) {
                    return reason.getMessage();
                }
            }).subscribeOn(Schedulers.boundedElastic()).flux();
        }
        return Flux.defer(() -> {
            var run = new Run(request);
            return run.evidence.guard(run.attempt(1).onErrorResume(error -> {
                if (run.started || !transientError(error) || request.deadlineMs() - System.currentTimeMillis() < 1000) {
                    return Flux.error(error);
                }
                return run.attempt(2);
            }));
        });
    }

    private static final class Unavailable extends RuntimeException {}

    private boolean transientError(Throwable error) {
        return error instanceof Unavailable || error instanceof WebClientRequestException
                || error instanceof WebClientResponseException response
                && Set.of(429, 502, 503, 504).contains(response.getStatusCode().value());
    }

    private record Execution(String messageId, int attempt, String grant) {}
    private record Function(String name, String description, JsonNode parameters) {}
    private record Payload(String messageId, int attempt, String grant, String model, long deadlineMs,
                           String question, String tripContext, String summary, List<ChatContext.Turn> history,
                           List<String> images, Collection<Function> tools) {}
    private record Result(String messageId, int attempt, String grant, String toolCallId, String result) {}

    private Mono<Void> signal(String path, Object body) {
        return client.post().uri(path).bodyValue(body).retrieve().toBodilessEntity()
                .timeout(Duration.ofSeconds(5)).then();
    }

    private final class Run {
        final Request request;
        final LiveEvidence evidence;
        final Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
        final Map<String, Function> functions = new LinkedHashMap<>();
        final Set<String> calls = new HashSet<>();
        volatile boolean started;
        int output;

        Run(Request request) {
            this.request = request;
            evidence = new LiveEvidence(request.question(), request.selection() != null
                    && request.selection().planId() != null && !request.selection().planId().isEmpty());
            for (var callback : tools.forMessage(request.messageId())) {
                var definition = callback.getToolDefinition();
                try {
                    var function = new Function(definition.name(), definition.description(),
                            json.readTree(definition.inputSchema()));
                    functions.put(function.name(), function);
                    callbacks.put(function.name(), callback);
                } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                    throw new IllegalStateException("工具定义错误");
                }
            }
        }

        void checkActive() {
            if (System.currentTimeMillis() >= request.deadlineMs()) throw reactor.core.Exceptions.propagate(new TimeoutException());
            if (streams.isCancelled(request.messageId())) throw new CancellationException();
            if (!streams.belongsTo(request.messageId(), request.userId())) throw new IllegalStateException("消息已失效");
        }

        Flux<String> attempt(int number) {
            return Flux.defer(() -> {
                checkActive();
                var key = new Execution(request.messageId(), number, UUID.randomUUID().toString());
                var events = new Events(key);
                var ctx = request.context();
                var body = new Payload(key.messageId(), number, key.grant(), request.model(), request.deadlineMs(),
                        request.question(), ctx.tripContext(), ctx.summary(), ctx.history(),
                        request.files().stream().map(UploadedFile::getFileUrl).toList(), functions.values());
                log.info("chat_run messageId={} attempt={} model={} promptVersion=chat-v2", key.messageId(), number, request.model());
                return client.post().uri("/stream").accept(MediaType.APPLICATION_NDJSON).bodyValue(body)
                        .retrieve().bodyToFlux(JsonNode.class)
                        .publishOn(Schedulers.boundedElastic(), 8)
                        .concatMap(events::accept, 1)
                        .concatWith(Mono.defer(() -> events.complete ? Mono.empty() :
                                Mono.error(new IllegalStateException("内部流缺少终态"))))
                        .doFinally(signal -> {
                            if (!events.complete) signal("/stop", key).subscribe(null,
                                    e -> log.warn("停止信号未送达 messageId={} attempt={}", key.messageId(), number));
                        });
            }).subscribeOn(Schedulers.boundedElastic());
        }

        private final class Events {
            private final Execution key;
            private int sequence;
            private volatile boolean complete;
            Events(Execution key) { this.key = key; }

            Mono<String> accept(JsonNode event) {
                if (!key.messageId().equals(event.path("messageId").textValue())
                        || !key.grant().equals(event.path("grant").textValue())
                        || !event.path("attempt").isInt() || key.attempt() != event.get("attempt").intValue()
                        || !event.path("sequence").isInt() || event.get("sequence").intValue() < 1) {
                    throw new IllegalStateException("内部事件授权或批次不匹配");
                }
                int next = event.get("sequence").intValue();
                if (next <= sequence) return Mono.empty();
                if (complete || next != ++sequence) throw new IllegalStateException("内部事件顺序错误");
                var payload = event.path("payload");
                return switch (event.path("type").asText()) {
                    case "delta" -> {
                        started = true;
                        if (!payload.isTextual() || payload.textValue().isEmpty()
                                || (output += payload.textValue().length()) > 32000) {
                            throw new IllegalStateException("回复内容无效");
                        }
                        yield Mono.just(payload.textValue());
                    }
                    case "toolCall" -> {
                        started = true;
                        yield invoke(payload, key);
                    }
                    case "complete" -> {
                        checkActive();
                        if (!started || !"".equals(payload.textValue())) throw new IllegalStateException("无效终态");
                        complete = true;
                        yield Mono.empty();
                    }
                    case "failed" -> Mono.error("unavailable".equals(payload.textValue())
                            ? new Unavailable() : new IllegalStateException("模型返回失败"));
                    default -> Mono.error(new IllegalStateException("未知内部事件"));
                };
            }
        }

        Mono<String> invoke(JsonNode payload, Execution key) {
            checkActive();
            conversations.requireConversationOwner(Long.valueOf(request.conversationId()), request.userId());
            String name = payload.path("name").asText();
            String id = payload.path("toolCallId").textValue();
            var args = payload.path("arguments");
            var definition = functions.get(name);
            if (definition == null || id == null || !id.matches("[a-zA-Z0-9_-]{1,96}") || !args.isObject()
                    || calls.size() >= 8 || !calls.add(id) || args.toString().length() > 8192) {
                throw new IllegalStateException("工具未授权或调用超限");
            }
            var fields = args.fieldNames();
            while (fields.hasNext()) {
                if (!definition.parameters().path("properties").has(fields.next())) {
                    throw new IllegalArgumentException("未知工具参数");
                }
            }
            for (var required : definition.parameters().path("required")) {
                if (!args.hasNonNull(required.asText())) throw new IllegalArgumentException("缺失工具参数");
            }
            var context = new ToolContext(Map.of("userId", request.userId(), "toolCallId", id,
                    "deadlineMs", request.deadlineMs(), "evidence", evidence));
            String value;
            try {
                value = callbacks.get(name).call(args.toString(), context);
                if ("prepareHotelBooking".equals(name)) {
                    var card = json.readTree(value);
                    value = json.writeValueAsString(Map.of("draftId", card.required("draftId").asText(),
                            "totalPriceCents", card.required("totalPrice").decimalValue().movePointRight(2).longValueExact(),
                            "status", "AWAITING_USER_CONFIRMATION"));
                }
            } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
                log.warn("工具不可用 messageId={} tool={} reason={}", key.messageId(), name, ex.getClass().getSimpleName());
                value = "{\"error\":\"tool_unavailable\"}";
            }
            checkActive();
            return signal("/result", new Result(key.messageId(), key.attempt(), key.grant(), id,
                    value == null ? "null" : value)).thenReturn("");
        }
    }
}
