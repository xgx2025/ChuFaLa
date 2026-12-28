package com.hope.chufala.infra.budget;

import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.mapper.PlanRunMapper.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

import java.util.ArrayList;
import java.util.List;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.invalid_request;

/** 读取时兑现等待期限。游标回放只在当前事务内采集，不持锁等待 SSE 客户端。 */
@Service
@RequiredArgsConstructor
@Transactional
public class PlanQueries {
    private final PlanRunMapper db;
    private final RunLedger ledger;

    private Run current(long user, String task) {
        var r = ledger.lock(user, task);
        ledger.expire(r, db.now());
        return r;
    }

    private Snapshot snapshot(Run r) {
        var view = read(r.publicJson, Snapshot.class);
        if (view == null || !r.taskId.equals(view.taskId()) || !Long.toString(r.eventSeq).equals(view.eventSeq())
                || view.status() != r.status || view.draftVersion() != r.draftVersion)
            throw new IllegalStateException("任务与公开快照不一致");
        return view;
    }

    public Snapshot snapshot(long user, String task) {
        return snapshot(current(user, task));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskList list(long user, String createRequestId, String cursor, int size) {
        principal(user);
        check(size > 0 && size <= 100, invalid_request);
        String active = db.active(user);
        if (active != null) current(user, active);
        Long time = null;
        String task = null;
        if (cursor != null) {
            check(cursor.matches("[0-9]{1,18}:[a-f0-9-]{36}"), invalid_request);
            time = Long.valueOf(cursor.substring(0, cursor.indexOf(':')));
            task = cursor.substring(cursor.indexOf(':') + 1);
        }
        var rows = db.list(user, createRequestId, time, task, size + 1);
        var items = rows.stream().limit(size).map(s -> new TaskSummary(s.taskId(), s.destination(),
                instant(s.updatedAt()), s.status(), instant(s.expiresAt()))).toList();
        String next = null;
        if (rows.size() > size) {
            var last = rows.get(size - 1);
            next = last.updatedAt() + ":" + last.taskId();
        }
        return new TaskList(items, next);
    }

    public List<PlanEvent> replay(long user, String task, String cursor) {
        var r = current(user, task);
        var view = snapshot(r);
        var snapshot = List.of(new PlanEvent("snapshot", view));
        if (cursor == null || !cursor.matches("0|[1-9][0-9]{0,18}")) return snapshot;
        long seq;
        try {
            seq = Long.parseLong(cursor);
        } catch (NumberFormatException invalid) {
            return snapshot;
        }
        if (seq < 0 || seq >= r.eventSeq || r.eventSeq - seq > 512) return snapshot;
        var result = new ArrayList<PlanEvent>();
        for (String json : db.events(task, seq, r.eventSeq)) {
            PlanEvent event;
            try {
                event = read(json, PlanEvent.class);
            } catch (IllegalStateException invalidEvent) {
                return snapshot;
            }
            if (event == null || !task.equals(event.data().taskId()) || !Long.toString(++seq).equals(event.data().eventSeq()))
                return snapshot;
            result.add(event);
        }
        return seq == r.eventSeq && view.equals(result.get(result.size() - 1).data()) ? List.copyOf(result) : snapshot;
    }

    public boolean expire(Key key) {
        var r = ledger.lock(key.userId(), key.taskId());
        return ledger.expire(r, db.now());
    }
}
