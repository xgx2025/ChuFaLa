package com.hope.chufala.infra.budget;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.mapper.PlanRunMapper.*;
import com.hope.chufala.model.dto.budget.BudgetContract;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.Status.*;

/** 由命令和执行事务共用。所有时间均为数据库纪元毫秒，状态变化必须附带同水位的公开事件。 */
@Component
@RequiredArgsConstructor
class RunLedger {
    private final PlanRunMapper db;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = BudgetContract.mapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    // 可调整的本地试点值，未启用清理或停机补偿。
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final long ROUND = 86_400_000L, TOTAL_WAIT = 3 * ROUND, LEASE = 60_000L;
    static final long INITIAL = 300_000L, STEP = 75_000L, ACTIVE = 450_000L;
    static final int MAX_REVISIONS = 2, MAX_REFRESH = 2, MAX_TAKEOVERS = 2;

    static String id() { return UUID.randomUUID().toString(); }
    static String instant(Long ms) { return ms == null ? null : Instant.ofEpochMilli(ms).toString(); }

    static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("规划快照编码失败", e);
        }
    }

    static <T> T read(String json, Class<T> type) {
        if (json == null) return null;
        try {
            return JSON.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("规划快照无法核验", e);
        }
    }

    static String digest(Object... values) {
        try {
            byte[] bytes = json(values).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void check(boolean ok, FailureReason reason) {
        if (!ok) throw new PlanConflict(reason);
    }

    static void one(int affected) {
        if (affected != 1) throw new IllegalStateException("规划写入条件已改变");
    }

    static void principal(long user) { check(user > 0, unauthorized); }

    Run lock(long user, String task) {
        principal(user);
        var r = db.lock(user, task);
        check(r != null && r.taskId.equals(task), not_found);
        check("budget-lg-v1".equals(r.workflowVersion) && r.schemaVersion == 2
                && "budget-pilot-2".equals(r.graphRevision), unavailable);
        return r;
    }

    static GraphRef graph(Run r) {
        return "Budget".equals(r.step)
                ? new GraphRef(r.graphGeneration, r.threadId, r.checkpointId, r.draftVersion) : null;
    }

    static boolean waiting(Run r) { return r.status == WAITING_CHOICE || r.status == WAITING_FINAL; }

    static void queue(Run r, long now) {
        r.status = QUEUED;
        r.activeSince = now;
        r.deadline = Math.min(r.departureEnd, now + Math.min(r.draftVersion == 0 ? INITIAL : STEP, ACTIVE - r.activeMs));
    }

    static void unbind(Run r) {
        r.workerId = null;
        r.pythonBinding = null;
        r.leaseUntil = null;
    }

    static void settle(Run r, long now) {
        if (r.activeSince != null) r.activeMs += now - r.activeSince;
        r.activeSince = r.deadline = null;
        unbind(r);
    }

    void close(Run r, String state, String operation, long now) {
        one(db.close(r, state, operation));
        r.waitedMs += now - r.waitingSince;
        r.interactionId = null;
        r.waitingSince = r.expiresAt = null;
    }

    boolean expire(Run r, long now) {
        if (waiting(r) && now >= r.expiresAt) {
            var card = db.card(r);
            if (card == null || card.expiresAt() != r.expiresAt) {
                // 不能证明这张卡已到期。保留内部引用与业务占用，撤下公开选项，停止自动扫描。
                r.epoch++;
                r.status = RECONCILING;
                publish(r, now, "progress");
                return false;
            }
            close(r, "EXPIRED", null, now);
            r.status = EXPIRED;
            publish(r, now, "expired");
            return true;
        }
        return false;
    }

    static String queuedDigest(Run r, String action, Object input) {
        return digest(r.taskId, r.workflowVersion, r.schemaVersion, r.graphRevision, action,
                r.step, r.snapshotDigest, graph(r), input);
    }

    void work(Run r, String action, String key, Object input, String request, String requestDigest, Object receipt) {
        var parent = graph(r);
        String hash = queuedDigest(r, action, input);
        // START、REFRESH 的完整输入在入队时已知。CHOOSE 需等复核时刻落定再绑定。
        if (parent != null) {
            var op = new Operation(r.taskId, r.workflowVersion, r.schemaVersion, r.graphRevision, r.epoch,
                    r.currentOperationId, BudgetContract.Step.Budget, hash);
            if ("START".equals(action)) {
                var snapshot = read(db.input(r.taskId, r.snapshotDigest), BudgetInput.class);
                hash = BudgetIdentity.start(op, r.deadline, parent, snapshot).operation().inputDigest();
            } else if (input instanceof Refresh refresh) {
                hash = BudgetIdentity.resume(op, r.deadline, parent, refresh).operation().inputDigest();
            }
        }
        db.operation(r.taskId, new Work(r.currentOperationId, action, hash, parent == null ? null : json(parent),
                json(input), "QUEUED", null, 0, null), key, request, requestDigest, receipt == null ? null : json(receipt));
    }

    void archive(Run r, Object snapshot) {
        r.snapshotDigest = digest(snapshot);
        db.archive(r.taskId, r.snapshotDigest, json(snapshot));
    }

    void publish(Run r, long now, String kind) { publish(r, now, kind, null, List.of()); }

    void publish(Run r, long now, String kind, Interrupted interrupt, List<Option> options) {
        r.updatedAt = now;
        r.eventSeq++;
        var actions = waiting(r) ? List.of(Action.decide, Action.cancel)
                : r.status == QUEUED || r.status == RUNNING ? List.of(Action.cancel) : List.<Action>of();
        var view = new Snapshot(r.taskId, r.workflowVersion, r.status, r.step, Long.toString(r.eventSeq),
                r.draftVersion, r.revisionCount, MAX_REVISIONS, actions, waiting(r) ? instant(r.expiresAt) : null,
                waiting(r) ? r.interactionId : null,
                interrupt == null ? null : interrupt.reason(), interrupt == null ? null : interrupt.refresh(),
                interrupt == null ? null : interrupt.draft().estimate(),
                options, r.planId == null ? null : r.planId.toString(), r.planId == null ? null : 1);
        r.publicJson = json(view);
        if (r.eventSeq == 1) db.insert(r);
        else one(db.update(r));
        // 每批次两个序号。进入核对后原操作还可再认领，新批次不能复用前次核对的序号。
        int ordinal = switch (r.status) {
            case QUEUED -> 0;
            case RUNNING -> 2 * r.epoch;
            default -> 2 * r.epoch + 1;
        };
        db.event(r, r.currentOperationId, kind, ordinal, json(new PlanEvent(kind, view)));
    }
}
