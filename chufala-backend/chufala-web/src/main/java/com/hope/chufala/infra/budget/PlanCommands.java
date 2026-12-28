package com.hope.chufala.infra.budget;

import com.hope.chufala.agent.TravelPreferenceService;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.mapper.PlanRunMapper.*;
import com.hope.chufala.model.dto.budget.BudgetContract.Step;
import com.hope.chufala.model.dto.budget.BudgetProtocol.Plan;
import com.hope.chufala.model.dto.budget.BudgetProtocol.Preview;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Arrays;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.Status.*;

/** 用户命令的事务边界。调用方只能传入已认证的本人编号，创建须经过 PlanAdmission。 */
@Service
@RequiredArgsConstructor
@Transactional(noRollbackFor = PlanConflict.Expired.class)
public class PlanCommands {
    private final PlanRunMapper db;
    private final RunLedger ledger;
    private final TravelPreferenceService preferences;

    record Signed(String optionId, Preview preview) {}
    record Selection(String interactionId, String interruptId, Preview preview) {}

    private static Plan normalize(Form f) {
        return new Plan(f.destination().strip(), f.startDate(), f.dayNum(), f.people(), f.roomCount(),
                f.preferences(), f.constraints(), f.checkIn(), f.checkOut(), f.budgetCents());
    }

    private static String creationKey(CreatePlan req, String revision) {
        return digest(normalize(req.plan()), revision);
    }

    public Created prior(long user, CreatePlan req, String revision) {
        Run run = db.created(user, req.requestId());
        if (run == null) return null;
        check(run.requestDigest.equals(creationKey(req, revision)), request_conflict);
        return read(db.receipt(run.taskId, req.requestId()).json(), Created.class);
    }

    private void free(long user) {
        var task = db.active(user);
        if (task != null) {
            var run = ledger.lock(user, task);
            ledger.expire(run, db.now());
            check(run.status == EXPIRED || run.status == CANCELLED || run.status == FAILED
                    || run.status == COMPLETED, active_task);
        }
    }

    void reserve(long user, String task) {
        principal(user);
        db.serialize(user);
        free(user);
        check(db.reserve(user, task) == 1, unavailable);
    }

    void release(long user, String task) { one(db.release(user, task)); }

    Created create(long user, CreatePlan req, String revision, long observed) {
        principal(user);
        db.serialize(user);
        var old = prior(user, req, revision);
        if (old != null) return old;
        var gate = db.gate(user);
        check(gate.revision() == observed && gate.pendingTaskId() == null, unavailable);
        free(user);
        Plan plan = normalize(req.plan());
        if (revision != null && plan.preferences().isEmpty()) {
            var saved = preferences.get(user);
            check(!saved.tags().isEmpty() && revision.equals(saved.revision()), request_conflict);
            plan = new Plan(plan.destination(), plan.startDate(), plan.dayNum(), plan.people(), plan.roomCount(),
                    saved.tags(), plan.constraints(), plan.checkIn(), plan.checkOut(), plan.budgetCents());
        }
        var r = new Run();
        r.createdAt = db.now();
        r.departureEnd = LocalDate.parse(plan.startDate()).plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
        check(r.createdAt < r.departureEnd, invalid_request);
        r.taskId = id();
        r.userId = user;
        r.createRequestId = req.requestId();
        r.requestDigest = creationKey(req, revision);
        r.workflowVersion = "budget-lg-v1";
        r.schemaVersion = 2;
        r.graphRevision = "budget-pilot-2";
        r.graphGeneration = 1;
        r.threadId = id();
        r.destination = plan.destination();
        r.planJson = json(plan);
        r.step = Step.FetchCandidates.name();
        r.currentOperationId = id();
        queue(r, r.createdAt);
        var receipt = new Created(r.taskId, r.workflowVersion, QUEUED, "1");
        ledger.work(r, "STEP", r.step + ":1", plan, req.requestId(), r.requestDigest, receipt);
        ledger.publish(r, r.createdAt, "progress");
        return receipt;
    }

    private <T> T replay(Run r, String request, String action, String hash, Class<T> type) {
        var receipt = db.receipt(r.taskId, request);
        if (receipt == null) return null;
        check(action.equals(receipt.action()) && hash.equals(receipt.digest()), request_conflict);
        return read(receipt.json(), type);
    }

    private long time(Run r) {
        long now = db.now();
        if (ledger.expire(r, now) || r.status == EXPIRED) throw new PlanConflict.Expired();
        return now;
    }

    public Accepted decide(long user, String task, Decision decision) {
        return decide(user, task, decision, true);
    }

    public Accepted decide(long user, String task, Decision decision, boolean enabled) {
        var r = ledger.lock(user, task);
        String hash = digest(decision);
        var old = replay(r, decision.requestId(), "CHOOSE", hash, Accepted.class);
        if (old != null) return old;
        long now = time(r);
        check(enabled, unavailable);
        check(r.draftVersion == decision.baseDraftVersion(), stale_draft);
        check(waiting(r) && decision.interactionId().equals(r.interactionId), stale_interaction);
        var card = db.card(r);
        check(card != null && card.expiresAt() == r.expiresAt, stale_interaction);
        var signed = Arrays.stream(read(card.optionsJson(), Signed[].class))
                .filter(o -> o.optionId.equals(decision.optionId())).findFirst()
                .orElseThrow(() -> new PlanConflict(invalid_option));
        check(signed.preview.change() == null ? r.status == WAITING_FINAL
                : r.status == WAITING_CHOICE && r.revisionCount < MAX_REVISIONS, invalid_option);
        var selection = new Selection(r.interactionId, card.interruptId(), signed.preview);
        now = time(r);
        r.currentOperationId = id();
        ledger.close(r, "CONSUMED", r.currentOperationId, now);
        queue(r, now);
        var receipt = new Accepted(task, r.currentOperationId, r.draftVersion, QUEUED, Long.toString(r.eventSeq + 1));
        ledger.work(r, "CHOOSE", "choice:" + selection.interactionId(), selection, decision.requestId(), hash, receipt);
        ledger.publish(r, now, "decision_accepted");
        return receipt;
    }

    public Cancelled cancel(long user, String task, String request) {
        var r = ledger.lock(user, task);
        check(request != null && request.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"), invalid_request);
        String hash = digest("CANCEL", task);
        var old = replay(r, request, "CANCEL", hash, Cancelled.class);
        if (old != null) return old;
        long now = time(r);
        check(r.status != SAVING && r.frozenDigest == null, saving);
        check(r.status == QUEUED || r.status == RUNNING || waiting(r), stale_interaction);
        if (waiting(r)) ledger.close(r, "CANCELLED", null, now);
        else {
            var work = db.work(task, r.currentOperationId);
            one(db.phase(work.id(), "CANCELLED", work.retries(), null));
        }
        r.epoch++;
        settle(r, now);
        r.status = CANCELLED;
        r.currentOperationId = id();
        var receipt = new Cancelled(task, CANCELLED, Long.toString(r.eventSeq + 1));
        db.operation(task, new Work(r.currentOperationId, "CANCEL", hash, null, null, "DONE", null, 0, null),
                "cancel", request, hash, json(receipt));
        ledger.publish(r, now, "cancelled");
        return receipt;
    }
}
