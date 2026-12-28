package com.hope.chufala.infra.budget;

import com.hope.chufala.infra.budget.PlanWorkers.Lease;
import com.hope.chufala.model.dto.budget.BudgetContract;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.BudgetProtocol.InternalError;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** 单地址试点。每次认领前确认具体进程，所有写、查、停均使用该绑定。无 POST 重试。 */
@Component
@Slf4j
public class BudgetGraphClient {
    private static final com.fasterxml.jackson.databind.ObjectMapper WIRE = BudgetContract.mapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .version(HttpClient.Version.HTTP_1_1).build();
    @Value("${ai.internal.url:http://127.0.0.1:8010}")
    private String url;
    @Value("${ai.internal.token:}")
    private String token;

    private HttpRequest.Builder request(String path, long millis) throws IOException {
        var uri = URI.create(url);
        if (millis <= 0 || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || !List.of("http", "https").contains(uri.getScheme())
                || !token.matches("[!-~]+")) throw new IOException("图服务不可用");
        return HttpRequest.newBuilder(uri.resolve("/internal/v2/" + path)).timeout(Duration.ofMillis(millis))
                .header("Authorization", "Bearer " + token);
    }

    static final class ServiceUnavailable extends IOException {}

    private <T> T exchange(HttpRequest request, Class<T> type) throws IOException, InterruptedException {
        var reply = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (reply.statusCode() == 503 && new InternalError(ErrorCode.unavailable)
                .equals(WIRE.readValue(reply.body(), InternalError.class)))
            throw new ServiceUnavailable();
        if (reply.statusCode() != 200) throw new IOException("图响应 " + reply.statusCode());
        var data = WIRE.readValue(reply.body(), type);
        if (data == null) throw new IOException("图响应为空");
        return data;
    }

    public String binding() {
        try {
            var cap = exchange(request("capabilities", 3000).GET().build(), GraphCapabilities.class);
            if (cap.storageReady()) return "single:" + cap.boot();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException ignored) {
            // 未确认身份和存储前不认领。
        }
        return null;
    }

    private <T> T post(Lease l, String path, Object body, long millis, Class<T> type)
            throws IOException, InterruptedException {
        var req = request("plans/" + path, millis)
                .header("X-AI-Owner", l.binding().substring(l.binding().indexOf(':') + 1))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(WIRE.writeValueAsBytes(body))).build();
        return exchange(req, type);
    }

    OperationResult execute(Lease l, Object request) throws IOException, InterruptedException {
        String path = request instanceof StepRequest ? "step" : request instanceof StartRequest ? "start" : "resume";
        return post(l, path, request, l.deadline() - System.currentTimeMillis() - 3500, OperationResult.class);
    }

    Inspection inspect(Lease l) throws IOException, InterruptedException {
        var proof = post(l, "inspect", new InspectRequest(l.operation(), l.deadline(), l.graph()),
                Math.min(3000, l.deadline() - System.currentTimeMillis()), Inspection.class);
        if (!proof.operation().equals(l.operation()) || !Objects.equals(proof.graph(), l.graph()))
            throw new IOException("查证绑定不符");
        return proof;
    }

    void stop(Lease l) {
        String delivery = "unconfirmed";
        try {
            var receipt = post(l, "stop", new StopRequest(l.operation(), System.currentTimeMillis() + 2000, l.graph()),
                    2000, StopReceipt.class);
            if (l.operation().equals(receipt.operation()) && Objects.equals(l.graph(), receipt.graph()))
                delivery = receipt.delivery();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // stop 与是否执行成功无关，结果只能按原操作查证。
        }
        log.info("budget stop op={} delivery={}", l.operation().operationId().substring(0, 8), delivery);
    }
}
