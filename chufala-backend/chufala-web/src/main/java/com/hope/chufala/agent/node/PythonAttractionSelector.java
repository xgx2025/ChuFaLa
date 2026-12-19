package com.hope.chufala.agent.node;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.hope.chufala.agent.node.PlanItineraryNode.PlanVo;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** v1 内部协议。只发送选点需要的数据，不透传用户身份、图片或酒店报价。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "ai.planning.selector", havingValue = "python")
final class PythonAttractionSelector implements AttractionSelector {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> {
                for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final URI endpoint;
    private final String token;

    PythonAttractionSelector(@Value("${ai.internal.url:http://127.0.0.1:8010}") String url,
                             @Value("${ai.internal.token:}") String token) {
        var base = URI.create(url);
        if (base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                || base.getFragment() != null || !List.of("http", "https").contains(base.getScheme())
                || !token.matches("[!-~]+")) {
            throw new IllegalArgumentException("请检查景点选择服务地址与内部凭证");
        }
        this.endpoint = base.resolve("/internal/v1/plans/select-attractions");
        this.token = token;
    }

    record Candidate(String id, String name, String address, String openTime, String tags, Long priceCents) {}
    record Request(String taskId, String destination, String startDate, int dayNum, int people,
                   long budgetCents, List<String> preferences, List<Candidate> candidates) {}
    record Usage(Integer inputTokens, Integer outputTokens) {}
    record Response(String taskId, String model, String promptVersion, Usage usage, List<PlanVo.Schedule> schedules) {}

    private static Long cents(Double yuan) {
        if (yuan == null || !Double.isFinite(yuan) || yuan < 0) return null;
        return BigDecimal.valueOf(yuan).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    static Request request(String taskId, UserPlanDTO plan, Collection<AttractionInfoVO> candidates) {
        var snapshot = candidates.stream().map(a -> new Candidate(a.getId(), a.getName(), a.getAddress(),
                a.getOpenTime(), a.getTags(), cents(a.getPrice()))).toList();
        return new Request(taskId, plan.getDestination(), plan.getStartDate().toString(), plan.getDayNum(),
                plan.getPeople(), cents(plan.getBudget()), plan.getPreferences(), snapshot);
    }

    static Response decode(String taskId, byte[] bytes) throws IOException {
        var reply = JSON.readValue(bytes, Response.class);
        if (reply == null || !taskId.equals(reply.taskId()) || !"deepseek-flash".equals(reply.model())
                || !"attractions-v1".equals(reply.promptVersion()) || reply.usage() == null
                || reply.usage().inputTokens() != null && reply.usage().inputTokens() < 0
                || reply.usage().outputTokens() != null && reply.usage().outputTokens() < 0) {
            throw new IOException("景点选择响应与请求不符");
        }
        return reply;
    }

    @Override
    public PlanVo select(String taskId, UserPlanDTO plan, Collection<AttractionInfoVO> candidates) {
        long started = System.nanoTime();
        String failure = "invalid_request";
        Usage usage = new Usage(null, null);
        try {
            byte[] body = JSON.writeValueAsBytes(request(taskId, plan, candidates));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            failure = "transport";
            var result = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (result.statusCode() != 200) {
                failure = "http_" + result.statusCode();
                throw new IllegalStateException("景点选择服务调用失败");
            }
            failure = "invalid_response";
            var reply = decode(taskId, result.body());
            usage = reply.usage();
            failure = "none";
            return new PlanVo(reply.schedules());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            failure = "interrupted";
            throw new IllegalStateException("景点选择已中断");
        } catch (IOException ex) {
            if (ex instanceof HttpTimeoutException) failure = "timeout";
            // 网络和解析异常可能含请求或响应原文，不向任务日志传播。
            throw new IllegalStateException("景点选择服务不可用或返回格式错误");
        } finally {
            log.info("plan_model taskId={} node=PlanVo model=deepseek-flash promptVersion=attractions-v1 "
                            + "inputTokens={} outputTokens={} elapsedMs={} failure={}",
                    taskId, usage.inputTokens(), usage.outputTokens(), (System.nanoTime() - started) / 1_000_000, failure);
        }
    }
}
