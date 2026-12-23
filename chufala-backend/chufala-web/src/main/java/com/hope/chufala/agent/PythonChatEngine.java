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
import com.hope.chufala.security.ToolUserContext;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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
public class PythonChatEngine implements ChatEngine {
    private final ChatTools tools;
    private final ChatStreamManager streams;
    private final IAiConversationService conversations;
    private final ObjectMapper json;
    private final WebClient client;
    @Autowired
    private TripAdjustments adjustments;

    public PythonChatEngine(ChatTools tools, ChatStreamManager streams,
                            IAiConversationService conversations, ObjectMapper json,
                            @Value("${ai.internal.url:http://127.0.0.1:8010}") String url,
                            @Value("${ai.internal.token:}") String token) {
        this.tools = tools;
        this.streams = streams;
        this.conversations = conversations;
        this.json = json;
        if (!configured(url, token)) {
            this.client = null;
            return;
        }
        this.client = WebClient.builder().baseUrl(url + "/internal/v1/chat")
                .clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()))
                .defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    private static final java.util.regex.Pattern RAIN_REQUEST = java.util.regex.Pattern.compile(
            "(?s).*第([1-9]|1[0-4]|[一二三四五六七八九]|十[一二三四]?)天(?:会|有|可能|预计|要)?"
            + "(?:下|有)?(?:小|大|暴|中)?雨[，, 。]*只(?:换|改|替换|更换)(?:掉)?上午(?:的)?(?:室外|户外)(?:的)?景点[。！!？? ]*");

    static int rainDay(String question) {
        var match = RAIN_REQUEST.matcher(question);
        if (!match.matches()) return 0;
        String number = match.group(1);
        if (Character.isDigit(number.charAt(0))) return Integer.parseInt(number);
        return List.of("", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "十一", "十二", "十三", "十四").indexOf(number);
    }

    @Override
    public Flux<String> stream(Request request) {
        log.info("chat_route messageId={} engine=python model={}", request.messageId(), request.model());
        if (client == null) return Flux.error(new Unavailable());
        // Explicit, narrowly scoped command. Arbitrary model text cannot publish a proposal.
        int day = request.files().isEmpty() ? rainDay(request.question()) : 0;
        if (day > 0) {
            return Mono.fromCallable(() -> {
                try {
                    var card = adjustments.propose(request.userId(), Long.parseLong(request.messageId()), request.selection(), day);
                    if (streams.isCancelled(request.messageId())) throw new CancellationException();
                    streams.publish(request.messageId(),"tripProposal",json.writeValueAsString(card));
                    return "我按你说的雨天情况拟了第" + day + "天上午的替换方案。请核对差异，确认前不会改变行程。";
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

    private static boolean configured(String url, String token) {
        try {
            var uri = java.net.URI.create(url);
            return uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null
                    && uri.getFragment() == null && Set.of("http", "https").contains(uri.getScheme())
                    && token.matches("[!-~]+");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static final class ProviderFailure extends RuntimeException {}
    private static final class Unavailable extends RuntimeException {}

    private boolean transientError(Throwable error) {
        return error instanceof Unavailable || error instanceof WebClientRequestException
                || error instanceof WebClientResponseException response
                && Set.of(429, 502, 503, 504).contains(response.getStatusCode().value());
    }

    private record Execution(String messageId, int attempt, String grant) {}
    private record Payload(String messageId, int attempt, String grant, String model, long deadlineMs,
                           String question, String tripContext, String summary, List<ChatContext.Turn> history,
                           List<String> images, Collection<ChatTools.Definition> tools) {}
    private record Result(String messageId, int attempt, String grant, String toolCallId, String result) {}

    private Mono<Void> signal(String path, Object body) {
        return client.post().uri(path).bodyValue(body).retrieve().toBodilessEntity()
                .timeout(Duration.ofSeconds(5)).then();
    }

    private final class Run {
        final Request request;
        final LiveEvidence evidence;
        final Map<String, ChatTools.Tool> callbacks = new LinkedHashMap<>();
        final Map<String, ChatTools.Definition> functions = new LinkedHashMap<>();
        final Set<String> calls = new HashSet<>();
        volatile boolean started;
        int output;

        Run(Request request) {
            this.request = request;
            evidence = new LiveEvidence(request.question(), request.selection() != null
                    && request.selection().planId() != null && !request.selection().planId().isEmpty());
            for (var callback : tools.forMessage(request.messageId())) {
                var definition = callback.definition();
                functions.put(definition.name(), definition);
                callbacks.put(definition.name(), callback);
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
                        .doOnError(e -> log.warn("chat_failure messageId={} attempt={} sequence={} reason={}",
                                key.messageId(), number, events.sequence, e.getClass().getSimpleName()))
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
                    throw new SecurityException("内部事件授权或批次不匹配");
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
                        if (output == 0 || !"".equals(payload.textValue())) throw new IllegalStateException("无效终态");
                        complete = true;
                        yield Mono.empty();
                    }
                    case "failed" -> Mono.error("unavailable".equals(payload.textValue())
                            ? new Unavailable() : new ProviderFailure());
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
                throw new SecurityException("工具未授权或调用超限");
            }
            var fields = args.fieldNames();
            while (fields.hasNext()) {
                var field = fields.next();
                var spec = definition.parameters().path("properties").path(field);
                var value = args.get(field);
                if (spec.isMissingNode() || ("integer".equals(spec.path("type").asText())
                        ? !value.isInt() || value.intValue() <= 0 : !value.isTextual())) {
                    throw new IllegalArgumentException("工具参数无效");
                }
            }
            for (var required : definition.parameters().path("required")) {
                if (!args.hasNonNull(required.asText())) throw new IllegalArgumentException("缺失工具参数");
            }
            var context = new ToolUserContext(request.userId(), request.messageId(), id, request.deadlineMs(), evidence);
            log.info("chat_tool messageId={} attempt={} tool={} count={}", key.messageId(), key.attempt(), name, calls.size());
            String value;
            try {
                value = callbacks.get(name).call(args, context);
            } catch (com.hope.chufala.common.exception.ForbiddenException | SecurityException | CancellationException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                log.warn("工具不可用 messageId={} tool={} reason={}", key.messageId(), name, ex.getClass().getSimpleName());
                value = "{\"error\":\"tool_unavailable\"}";
            }
            checkActive();
            return signal("/result", new Result(key.messageId(), key.attempt(), key.grant(), id,
                    value == null ? "null" : value))
                    .doOnError(e -> log.warn("chat_failure messageId={} attempt={} stage=tool_result",
                            key.messageId(), key.attempt())).thenReturn("");
        }
    }
}
