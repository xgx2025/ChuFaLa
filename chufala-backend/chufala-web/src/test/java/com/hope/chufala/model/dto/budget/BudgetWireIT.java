package com.hope.chufala.model.dto.budget;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.model.dto.budget.BudgetContract.*;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 仅由 Python 隔离夹具启动。直接发送 Jackson 字节，不注册 Spring 客户端或调度器。 */
class BudgetWireIT {
    private static final JsonMapper JSON = BudgetContract.mapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(3)).build();

    private static String id() { return UUID.randomUUID().toString(); }
    private static long deadline() { return System.currentTimeMillis() + 30_000; }

    private static Operation op(Operation old, int epoch, Step step, String operationId) {
        return new Operation(old.taskId(), old.workflowVersion(), old.schemaVersion(), old.graphRevision(),
                epoch, operationId, step, old.inputDigest());
    }

    private record Worker(URI base, String boot) {
        static Worker local(String name) {
            int port = Integer.parseInt(System.getenv("CHUFALA_TEST_GRAPH_" + name));
            String boot = System.getenv("CHUFALA_TEST_BOOT_" + name);
            assertTrue(boot.matches("[a-f0-9]{32}"));
            return new Worker(URI.create("http://127.0.0.1:" + port + "/internal/v2/plans/"), boot);
        }

        HttpResponse<byte[]> send(String path, Object body) throws Exception {
            var req = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(12))
                    .header("Authorization", "Bearer test-only").header("X-AI-Owner", boot)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
            return HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        }

        <T> T post(String path, Object body, Class<T> type) throws Exception {
            var response = send(path, body);
            assertEquals(200, response.statusCode(), path);
            return JSON.readValue(response.body(), type);
        }

        void reject(String path, Object body, ErrorCode reason) throws Exception {
            var response = send(path, body);
            assertEquals(reason.httpStatus, response.statusCode(), path);
            assertEquals(reason, JSON.readValue(response.body(), BudgetProtocol.InternalError.class).error());
        }
    }

    private static GraphRef next(OperationResult result) {
        var g = result.graph();
        return new GraphRef(g.graphGeneration(), g.threadId(), result.checkpointId(),
                ((Interrupted) result.outcome()).draft().draftVersion());
    }

    @Test
    void javaBytesThroughCrashAndTakeover() throws Exception {
        var a = Worker.local("A");
        var b = Worker.local("B");
        var crash = Worker.local("CRASH");
        StartRequest fixture;
        try (var source = getClass().getResourceAsStream("/budget/contract/internal.json")) {
            fixture = JSON.treeToValue(JSON.readTree(Objects.requireNonNull(source)).at("/start/body"), StartRequest.class);
        }
        var snap = fixture.snapshot();
        var step = new Operation(id(), "budget-lg-v1", 2, "budget-pilot-2", 1, id(), Step.FetchCandidates, "0".repeat(64));
        var fetch = BudgetIdentity.step(step, deadline(), snap.plan(), snap.state());
        var idle = a.post("stop", new StopRequest(fetch.operation(), deadline(), null), StopReceipt.class);
        assertEquals(new StopReceipt(fetch.operation(), null, "not_running"), idle);
        var fetched = a.post("step", fetch, OperationResult.class);
        assertEquals(fetch.operation(), fetched.operation());
        assertInstanceOf(StepDone.class, fetched.outcome());
        var graph = new GraphRef(1, id(), null, 0);
        var start = BudgetIdentity.start(op(step, 2, Step.Budget, id()), deadline(), graph, snap);
        var raw = JSON.<ObjectNode>valueToTree(start);
        ((ObjectNode) raw.required("operation")).put("graphRevision", "budget-pilot-1");
        a.reject("start", raw, ErrorCode.invalid_request);
        a.reject("start", new StartRequest(start.operation(), 1, graph, snap), ErrorCode.deadline);
        var bad = JSON.<ObjectNode>valueToTree(start);
        ((ObjectNode) bad.at("/snapshot/roomPrices/0")).put("priceCents", 1);
        a.reject("start", bad, ErrorCode.invalid_request);
        var first = a.post("start", start, OperationResult.class);
        assertEquals(start.operation(), first.operation());
        var switched = BudgetIdentity.start(op(step, 2, Step.Budget, id()), deadline(), graph, snap);
        assertEquals(start.operation().inputDigest(), switched.operation().inputDigest());
        b.reject("start", switched, ErrorCode.stale_parent);
        var wait = assertInstanceOf(Interrupted.class, first.outcome());
        assertEquals(111000, wait.draft().estimate().totalCents());
        assertEquals(BudgetIdentity.evidence(snap), wait.draft().draftDigest());
        var preview = wait.options().get(1);
        assertEquals(BudgetIdentity.preview(first.operation(), graph, wait.draft().draftDigest(), preview.change()),
                preview.previewDigest());
        var prices = new ArrayList<>(snap.roomPrices());
        var p = prices.get(0);
        prices.set(0, new RoomPrice(p.hotelId(), "499", p.date(), 18000L, "2030-03-31T01:01:00Z", "合成房价"));
        Collections.reverse(prices);
        var fresh = new BudgetInput(snap.plan(), snap.state(), snap.starts(), List.of(), List.of(), prices);
        var changed = new Refresh(wait.interruptId(), id(), fresh);
        var refresh = BudgetIdentity.resume(op(step, 3, Step.Budget, id()), deadline(), next(first), changed);
        assertThrows(IOException.class, () -> crash.send("resume", refresh));
        var owner = op(refresh.operation(), 4, Step.Budget, refresh.operation().operationId());
        var inspect = new InspectRequest(owner, deadline(), refresh.graph());
        var found = b.post("inspect", inspect, Inspection.class);
        assertEquals(InspectionStatus.FOUND, found.status());
        assertEquals(owner, found.operation());
        var second = found.result();
        assertEquals(owner, second.operation());
        assertEquals(refresh.graph(), second.graph());
        var card = assertInstanceOf(Interrupted.class, second.outcome());
        assertEquals(WaitReason.price_changed, card.reason());
        assertEquals(new RefreshDiff(1, 111000, List.of(RefreshSource.nightly_room)), card.refresh());
        assertEquals(99000, card.draft().estimate().totalCents());
        assertNotEquals(wait.interruptId(), card.interruptId());
        assertEquals(2, card.draft().draftVersion());
        assertEquals(0, card.draft().revisionCount());
        assertEquals(BudgetIdentity.evidence(fresh), card.draft().draftDigest());
        String key = BudgetIdentity.preview(owner, second.graph(), card.draft().draftDigest(), null);
        assertEquals(List.of(new Preview(null, key)), card.options());
        var same = BudgetIdentity.resume(owner, deadline(), refresh.graph(), changed);
        assertEquals(owner, same.operation());
        assertEquals(second, b.post("resume", same, OperationResult.class));
        a.reject("resume", refresh, ErrorCode.stale_parent);
        var choose = op(step, 5, Step.Budget, id());
        var time = "2030-03-31T01:02:00Z";
        var proof = card.draft().draftDigest();
        var confirmation = new Choose(card.interruptId(), id(), key, time, proof);
        for (var forged : List.of(
                new Choose(card.interruptId(), changed.invalidatedInteractionId(), key, time, proof),
                new Choose(card.interruptId(), id(), preview.previewDigest(), time, proof),
                new Choose(card.interruptId(), id(), key, time, wait.draft().draftDigest()),
                new Choose(card.interruptId(), id(), key, p.sampledAt(), proof))) {
            b.reject("resume", BudgetIdentity.resume(choose, deadline(), next(second), forged), ErrorCode.stale_parent);
        }
        b.reject("resume", BudgetIdentity.resume(choose, deadline(), next(first), confirmation), ErrorCode.stale_parent);
        var request = BudgetIdentity.resume(choose, deadline(), next(second), confirmation);
        b.reject("inspect", new InspectRequest(op(owner, 4, Step.Budget, id()), deadline(), refresh.graph()),
                ErrorCode.stale_parent);
        var done = b.post("resume", request, OperationResult.class);
        assertEquals(new Ready(SaveReason.price_confirmed, card.draft()), done.outcome());
        assertEquals(done, a.post("resume", request, OperationResult.class));
        assertEquals(done, a.post("inspect", new InspectRequest(request.operation(), deadline(), request.graph()),
                Inspection.class).result());
        var altered = new Choose(card.interruptId(), confirmation.interactionId(), key, "2030-03-31T01:03:00Z", proof);
        assertNotEquals(request.operation(), BudgetIdentity.resume(choose, deadline(), next(second), altered).operation());
        b.reject("resume", BudgetIdentity.resume(choose, deadline(), next(second), altered), ErrorCode.stale_parent);
        System.out.printf("P5a task=%s refresh=%s d2=%s%n", step.taskId().substring(0, 8),
                owner.operationId().substring(0, 8), proof.substring(0, 16));
    }
}
