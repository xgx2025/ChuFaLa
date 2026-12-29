package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.LiveEvidence;

import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.agent.node.TripAdjustments;
import com.hope.chufala.agent.node.PlanConstraintException;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.vo.ChatProgress;
import com.hope.chufala.model.vo.ChatProgress.Detail;
import com.hope.chufala.model.vo.ChatProgress.Kind;
import com.hope.chufala.model.vo.ChatProgress.State;
import com.hope.chufala.model.vo.ChatProgress.Step;
import com.hope.chufala.model.vo.ChatProgress.Topic;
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
    private PythonEndpoints endpoints;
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
            AiEvents.record("model_skip", "chat", request.messageId(), 1, "route", "proposal");
            return Mono.fromCallable(() -> {
                if (streams.isCancelled(request.messageId())) throw new CancellationException();
                var progress = new Progress(request);
                progress.start(Kind.TRIP);
                try {
                    var card = adjustments.propose(request.userId(), Long.parseLong(request.messageId()), request.selection(), day);
                    if (streams.isCancelled(request.messageId())) throw new CancellationException();
                    streams.publish(request.messageId(),"tripProposal",json.writeValueAsString(card));
                    progress.finish(State.DONE, ChatStepDetails.proposal(card.diff()));
                    return "我按你说的雨天情况拟了第" + day + "天上午的替换方案。请核对差异，确认前不会改变行程。";
                } catch (PlanConstraintException reason) {
                    progress.finish(State.EMPTY);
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
                // 思考摘要不算作正文或工具调用，仍可在首段前按原规则重试一次。
                if (run.progress.isThinking()) run.progress.finish(State.UNAVAILABLE);
                return run.attempt(2);
            }).onErrorResume(InvalidForecast.class, ignored -> Flux.empty()),
                    () -> AiEvents.record("degraded", "chat", request.messageId(), 0, "reason", "unverified"));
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
    private static final class InvalidForecast extends RuntimeException {}
    private static final class Unavailable extends RuntimeException {}

    private boolean transientError(Throwable error) {
        if (error instanceof WebClientResponseException response && response.getStatusCode().value() == 503) {
            try {
                JsonNode body = json.readTree(response.getResponseBodyAsByteArray());
                if (body != null && "not_configured".equals(body.path("error").asText())) return false;
            } catch (java.io.IOException ignored) {
                // 无结构化错误的网关 503 仍按暂时不可用处理。
            }
        }
        return error instanceof Unavailable || error instanceof WebClientRequestException
                || error instanceof WebClientResponseException response
                && Set.of(429, 502, 503, 504).contains(response.getStatusCode().value());
    }

    private record Execution(String messageId, int attempt, String grant) {}
    private record Payload(String messageId, int attempt, String grant, String model, long deadlineMs,
                           String question, String tripContext, String summary, List<ChatContext.Turn> history,
                           List<String> images, Collection<ChatTools.Definition> tools) {}
    private record Result(String messageId, int attempt, String grant, String toolCallId, String result) {}

    private WebClient bind(Request request, int number) {
        if (endpoints == null || !endpoints.enabled()) return client;
        try {
            var owner = endpoints.choose(request.model());
            AiEvents.record("owner", "chat", request.messageId(), number, "instance", owner.alias());
            return client.mutate().baseUrl(owner.base() + "/internal/v1/chat")
                    .defaultHeader(PythonEndpoints.HEADER, owner.boot()).build();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (java.io.IOException unavailable) {
            throw new Unavailable();
        }
    }

    private Mono<Void> signal(WebClient bound, String path, Object body, Execution key) {
        return bound.post().uri(path).bodyValue(body).retrieve().bodyToMono(JsonNode.class)
                .timeout(Duration.ofSeconds(5))
                .switchIfEmpty(Mono.error(new ProviderFailure()))
                .doOnNext(reply -> {
                    String expected = "/stop".equals(path) ? "stopped" : "accepted";
                    if (!expected.equals(reply.path("status").asText())) throw new ProviderFailure();
                    String state = reply.path("delivery").asText();
                    AiEvents.record("signal", "chat", key.messageId(), key.attempt(), "stage", path,
                            "status", Set.of("registered", "closed", "signalled").contains(state) ? state : expected);
                })
                .doOnError(error -> AiEvents.record("signal", "chat", key.messageId(), key.attempt(),
                        "stage", path, "status", "unconfirmed")).then();
    }

    // 同一条消息的调用由 concatMap 串行处理。每次发完整快照，恢复时无需对增量计数。
    private final class Progress {
        final Request request;
        final List<Step> steps = new ArrayList<>();
        long startedAt;

        Progress(Request request) { this.request = request; }

        void start(Kind kind) {
            startedAt = System.nanoTime();
            steps.add(new Step(kind, State.RUNNING));
            publish();
        }

        void finish(State state) {
            finish(state, null);
        }

        void finish(State state, Detail detail) {
            int last = steps.size() - 1;
            var step = steps.get(last);
            Integer elapsed = step.kind() == Kind.THINKING ? null
                    : (int) Math.min(300000, (System.nanoTime() - startedAt) / 1_000_000);
            steps.set(last, new Step(step.kind(), state, step.topics(), elapsed, step.summary(), detail));
            publish();
        }

        void finishTool(JsonNode args, String value) {
            if (value == null) {
                finish(State.EMPTY);
                return;
            }
            try {
                var data = json.readTree(value);
                State state = toolState(data);
                Kind kind = steps.get(steps.size() - 1).kind();
                finish(state, state == State.DONE ? ChatStepDetails.tool(kind, args, data) : null);
            } catch (java.io.IOException ignored) {
                finish(State.UNAVAILABLE);
            }
        }

        boolean isThinking() {
            if (steps.isEmpty()) return false;
            var last = steps.get(steps.size() - 1);
            return last.kind() == Kind.THINKING && last.state() == State.RUNNING;
        }

        // 同一轮的公开说明和主题只可追加。未协商摘要的旧服务仍可只给主题和耗时。
        void thinking(JsonNode payload) {
            var items = payload.path("topics");
            var elapsed = payload.path("elapsedMs");
            if (!items.isArray() || items.size() > 3 || !(elapsed.isNull()
                    || elapsed.isInt() && elapsed.intValue() >= 0 && elapsed.intValue() <= 300000)) {
                throw new ProviderFailure();
            }
            var topics = new ArrayList<Topic>();
            for (var item : items) {
                var topic = Topic.valueOf(item.asText());
                if (topics.contains(topic)) throw new ProviderFailure();
                topics.add(topic);
            }
            String summary = payload.path("summary").textValue();
            if (payload.hasNonNull("summary") && (summary == null || summary.isBlank()
                    || summary.codePointCount(0, summary.length()) > 150)) throw new ProviderFailure();
            var step = new Step(Kind.THINKING, elapsed.isNull() ? State.RUNNING : State.DONE,
                    List.copyOf(topics), elapsed.isNull() ? null : elapsed.intValue(), summary, null);
            if (isThinking()) {
                int last = steps.size() - 1;
                var previous = steps.get(last);
                int size = previous.topics().size();
                if (topics.size() < size || !topics.subList(0, size).equals(previous.topics())
                        || previous.summary() != null && (summary == null || !summary.startsWith(previous.summary()))
                        || previous.equals(step)) throw new ProviderFailure();
                steps.set(last, step);
            } else {
                steps.add(step);
            }
            publish();
        }

        void publish() {
            streams.progress(new ChatProgress(request.conversationId(), request.messageId(), List.copyOf(steps)));
        }
    }

    private static Kind publicKind(String name) {
        return switch (name) {
            case "findAttractionById", "findAttractionByCity", "searchAttractionsByKeyword" -> Kind.ATTRACTIONS;
            case "findHotelByAttraction" -> Kind.HOTELS;
            case "getHotelRoomsByHotelId", "getRoomInfoByRoomId", "getRoomAvailability" -> Kind.ROOMS;
            case "getCityForecast" -> Kind.WEATHER;
            case "queryHotelOrderByOrderId", "queryHotelOrderByUserIdPage" -> Kind.ORDERS;
            case "prepareHotelBooking" -> Kind.QUOTE;
            case "getCurrentTime" -> Kind.CLOCK;
            case "getCurrentUserNickname" -> Kind.PROFILE;
            default -> null;
        };
    }

    private static State toolState(JsonNode data) {
        if (data == null || data.isMissingNode() || data.has("error")) return State.UNAVAILABLE;
        if (data.isNull() || data.isArray() && data.isEmpty()
                || data.path("rooms").isArray() && data.path("rooms").isEmpty()
                || data.path("orders").isArray() && data.path("orders").isEmpty()) return State.EMPTY;
        return State.DONE;
    }

    private final class Run {
        final Request request;
        final Progress progress;
        final LiveEvidence evidence;
        final Map<String, ChatTools.Tool> callbacks = new LinkedHashMap<>();
        final Map<String, ChatTools.Definition> functions = new LinkedHashMap<>();
        final Set<String> calls = new HashSet<>();
        volatile boolean started;
        int output;

        Run(Request request) {
            this.request = request;
            progress = new Progress(request);
            var context = request.context();
            evidence = new LiveEvidence(request.question(), request.selection() != null
                    && request.selection().planId() != null && !request.selection().planId().isEmpty(),
                    !context.history().isEmpty() || !context.tripContext().isBlank() || !request.files().isEmpty());
            for (var callback : tools.forMessage(request.messageId(), request.photos())) {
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
                WebClient bound = bind(request, number);
                checkActive();
                var events = new Events(key, bound);
                var ctx = request.context();
                var body = new Payload(key.messageId(), number, key.grant(), request.model(), request.deadlineMs(),
                        request.question(), ctx.tripContext(), ctx.summary(), ctx.history(),
                        request.files().stream().map(UploadedFile::getFileUrl).toList(), functions.values());
                log.info("chat_run messageId={} attempt={} model={} promptVersion=chat-v4", key.messageId(), number, request.model());
                AiEvents.record("attempt", "chat", key.messageId(), number, "route", request.model());
                return bound.post().uri("/stream").header("X-Chat-Progress", "1")
                        .header("X-Chat-Thinking", "1")
                        .header("X-Chat-Summary", "1")
                        .header("X-Chat-Details", "1")
                        .accept(MediaType.APPLICATION_NDJSON).bodyValue(body)
                        .retrieve().bodyToFlux(JsonNode.class)
                        .publishOn(Schedulers.boundedElastic(), 8)
                        .concatMap(events::accept, 1)
                        .concatWith(Mono.defer(() -> events.complete ? Mono.empty() :
                                Mono.error(new IllegalStateException("内部流缺少终态"))))
                        .doOnError(e -> log.warn("chat_failure messageId={} attempt={} sequence={} reason={}",
                                key.messageId(), number, events.sequence, e.getClass().getSimpleName()))
                        .doFinally(signal -> {
                            if (!events.complete) signal(bound, "/stop", key, key).subscribe(null,
                                    e -> log.warn("停止信号未送达 messageId={} attempt={}", key.messageId(), number));
                        });
            }).subscribeOn(Schedulers.boundedElastic());
        }

        private final class Events {
            private final Execution key;
            private int sequence;
            private volatile boolean complete;
            private boolean answered;
            private boolean searching;
            private boolean canThink = true;
            private final WebClient bound;
            Events(Execution key, WebClient bound) { this.key = key; this.bound = bound; }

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
                String type = event.path("type").asText();
                if (searching && !"knowledge".equals(type) && !"failed".equals(type)) throw new ProviderFailure();
                if (progress.isThinking() && !"thinking".equals(type) && !"failed".equals(type)) throw new ProviderFailure();
                return switch (type) {
                    case "thinking" -> {
                        checkActive();
                        if (!canThink) throw new ProviderFailure();
                        progress.thinking(payload);
                        canThink = progress.isThinking();
                        yield Mono.empty();
                    }
                    case "knowledge" -> {
                        checkActive();
                        if (!started && sequence == 1 && "running".equals(payload.textValue()) && request.files().isEmpty()) {
                            canThink = false;
                            started = true;
                            searching = true;
                            progress.start(Kind.KNOWLEDGE);
                        } else if (searching && "done".equals(payload.path("status").textValue())) {
                            progress.finish(State.DONE, ChatStepDetails.knowledge(payload));
                            searching = false;
                        } else if (searching) {
                            progress.finish(switch (payload.asText()) {
                                case "done" -> State.DONE;
                                case "empty" -> State.EMPTY;
                                case "unavailable" -> State.UNAVAILABLE;
                                default -> throw new ProviderFailure();
                            });
                            searching = false;
                        } else throw new ProviderFailure();
                        yield Mono.empty();
                    }
                    case "delta" -> {
                        canThink = false;
                        started = true;
                        if (!payload.isTextual() || payload.textValue().isEmpty()
                                || (output += payload.textValue().length()) > 32000) {
                            throw new IllegalStateException("回复内容无效");
                        }
                        answered |= payload.textValue().codePoints().anyMatch(c ->
                                !Character.isWhitespace(c) && !Character.isSpaceChar(c));
                        yield Mono.just(payload.textValue());
                    }
                    case "toolCall" -> {
                        canThink = true;
                        started = true;
                        answered = false;
                        yield invoke(payload, key, bound);
                    }
                    case "complete" -> {
                        checkActive();
                        if (!answered || !"".equals(payload.textValue())) throw new IllegalStateException("无效终态");
                        complete = true;
                        yield Mono.empty();
                    }
                    case "failed" -> Mono.error("unavailable".equals(payload.textValue())
                            ? new Unavailable() : new ProviderFailure());
                    default -> Mono.error(new IllegalStateException("未知内部事件"));
                };
            }
        }

        RuntimeException invalidArgument(Execution key, String name, String reason) {
            AiEvents.record("tool", "chat", key.messageId(), key.attempt(), "tool", name,
                    "index", calls.size(), "status", "rejected", "reason", reason);
            // 仅在纯天气问题且尚未取得证据时由 Java 生成明确的降级提示。拒绝执行，也不重发。
            if ("getCityForecast".equals(name) && evidence.needsForecast()) return new InvalidForecast();
            return new IllegalArgumentException("工具参数无效");
        }

        Mono<String> invoke(JsonNode payload, Execution key, WebClient bound) {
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
                    throw invalidArgument(key, name, spec.isMissingNode() ? "unknown_field" : "invalid_type");
                }
            }
            for (var required : definition.parameters().path("required")) {
                if (!args.hasNonNull(required.asText())) throw invalidArgument(key, name, "missing_required");
            }
            var context = new ToolUserContext(request.userId(), request.messageId(), id, request.deadlineMs(), evidence);
            log.info("chat_tool messageId={} attempt={} tool={} count={}", key.messageId(), key.attempt(), name, calls.size());
            String value;
            long startedAt = System.nanoTime();
            String outcome = "failed";
            var kind = publicKind(name);
            if (kind != null) progress.start(kind);
            try {
                value = callbacks.get(name).call(args, context);
                outcome = "returned";
            } catch (com.hope.chufala.common.exception.ForbiddenException | SecurityException | CancellationException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                log.warn("工具不可用 messageId={} tool={} reason={}", key.messageId(), name, ex.getClass().getSimpleName());
                value = "{\"error\":\"tool_unavailable\"}";
            } finally {
                AiEvents.record("tool", "chat", key.messageId(), key.attempt(), "tool", name,
                        "index", calls.size(), "status", outcome, "elapsedMs", (System.nanoTime() - startedAt) / 1_000_000);
            }
            checkActive();
            if (kind != null) progress.finishTool(args, value);
            return signal(bound, "/result", new Result(key.messageId(), key.attempt(), key.grant(), id,
                    value == null ? "null" : value), key)
                    .doOnError(e -> log.warn("chat_failure messageId={} attempt={} stage=tool_result",
                            key.messageId(), key.attempt())).thenReturn("");
        }
    }
}
