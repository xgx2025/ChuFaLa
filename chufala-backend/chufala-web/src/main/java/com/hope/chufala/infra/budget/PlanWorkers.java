package com.hope.chufala.infra.budget;

import com.hope.chufala.infra.budget.PlanCommands.Selection;
import com.hope.chufala.agent.node.BudgetProjection;
import com.hope.chufala.infra.budget.PlanCommands.Signed;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.mapper.PlanRunMapper.*;
import com.hope.chufala.model.dto.budget.BudgetContract.*;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.Status.*;

/** 每次只认领或提交一个节点。远程调用者持有 Lease，不能持有数据库事务。 */
@Service
@RequiredArgsConstructor
@Transactional
public class PlanWorkers {
    private final PlanRunMapper db;
    private final RunLedger ledger;

    public record Lease(long user, String worker, String binding, Operation operation, GraphRef graph,
                        long deadline, boolean inspectFirst) {}

    private Operation operation(Run r, Work w) {
        return new Operation(r.taskId, r.workflowVersion, r.schemaVersion, r.graphRevision, r.epoch,
                w.id(), Step.valueOf(r.step), w.digest());
    }

    public Optional<Lease> claim(Key key, String worker, String binding) {
        check(worker != null && !worker.isBlank() && worker.length() <= 128 && binding != null
                && binding.matches("[A-Za-z0-9_-]{1,48}:[a-f0-9]{32}"), invalid_request);
        var r = ledger.lock(key.userId(), key.taskId());
        long now = db.now();
        boolean takeover = r.status == RUNNING && now >= r.leaseUntil;
        if (!takeover && r.status != QUEUED && r.status != RECONCILING) return Optional.empty();
        var w = db.work(r.taskId, r.currentOperationId);
        if (r.status == RECONCILING && (!"REVIEW".equals(w.phase()) || now < w.nextCheckAt()))
            return Optional.empty();
        if (!matchingParent(r, w)) {
            reconcile(r, w, now);
            return Optional.empty();
        }
        long deadline = takeover ? w.nextCheckAt() : Math.min(r.deadline, now + STEP);
        if (now >= deadline || takeover && w.retries() >= MAX_TAKEOVERS) {
            if (takeover) reconcile(r, w, now);
            else {
                r.status = now >= r.departureEnd ? EXPIRED : FAILED;
                settle(r, now);
                one(db.phase(w.id(), r.status.name(), w.retries(), null));
                ledger.publish(r, now, r.status == EXPIRED ? "expired" : "failed");
            }
            return Optional.empty();
        }
        r.epoch++;
        r.workerId = worker;
        r.pythonBinding = binding;
        r.leaseUntil = Math.min(now + LEASE, deadline);
        r.status = RUNNING;
        one(db.phase(w.id(), takeover ? "INSPECT" : "RUNNING", w.retries() + (takeover ? 1 : 0), deadline));
        ledger.publish(r, now, "progress");
        return Optional.of(new Lease(r.userId, worker, binding, operation(r, w), graph(r), deadline, takeover));
    }

    private Run lock(Lease lease) {
        return ledger.lock(lease.user(), lease.operation().taskId());
    }

    private static boolean matchingParent(Run r, Work w) {
        try {
            return Objects.equals(graph(r), read(w.parent(), GraphRef.class));
        } catch (IllegalStateException | IllegalArgumentException corrupt) {
            return false;
        }
    }

    private Work owned(Run r, Lease lease, long now) {
        check(r.status == RUNNING && r.leaseUntil > now && r.deadline > now
                && r.currentOperationId.equals(lease.operation().operationId())
                && r.workerId.equals(lease.worker()) && r.pythonBinding.equals(lease.binding()), request_conflict);
        var w = db.work(r.taskId, r.currentOperationId);
        check(operation(r, w).equals(lease.operation()) && w.nextCheckAt() == lease.deadline()
                && Objects.equals(graph(r), lease.graph())
                && Objects.equals(lease.graph(), read(w.parent(), GraphRef.class)), request_conflict);
        return w;
    }

    public void renew(Lease lease) {
        var r = lock(lease);
        long now = db.now();
        owned(r, lease, now);
        r.leaseUntil = Math.min(lease.deadline(), now + LEASE);
        one(db.update(r));
    }

    private void reconcile(Run r, Work w, long now) {
        r.epoch++;
        settle(r, now);
        r.status = RECONCILING;
        one(db.phase(w.id(), "UNKNOWN", w.retries(), now));
        ledger.publish(r, now, "progress");
    }

    void timeout(Key key) {
        var r = ledger.lock(key.userId(), key.taskId());
        long now = db.now();
        var w = db.work(r.taskId, r.currentOperationId);
        if (r.status == RUNNING && now >= w.nextCheckAt()) reconcile(r, w, now);
        else if ((r.status == QUEUED || r.status == RECONCILING && "REVIEW".equals(w.phase()))
                && now >= r.deadline) {
            r.status = now >= r.departureEnd ? EXPIRED : FAILED;
            settle(r, now);
            one(db.phase(w.id(), r.status.name(), w.retries(), null));
            ledger.publish(r, now, r.status == EXPIRED ? "expired" : "failed");
        }
    }

    public void uncertain(Lease lease) {
        var r = lock(lease);
        long now = db.now();
        reconcile(r, owned(r, lease, now), now);
    }

    private BudgetInput input(Run r) {
        var input = read(db.input(r.taskId, r.snapshotDigest), BudgetInput.class);
        check(input != null && digest(input).equals(r.snapshotDigest), unavailable);
        return input;
    }

    public record Checked(Lease lease, ResumeRequest request) {}

    record Job(Plan plan, Work work, BudgetInput input, Choose proof) {}

    private static boolean matches(Choose proof, Selection choice, BudgetInput base) {
        return proof != null && proof.interruptId().equals(choice.interruptId())
                && proof.interactionId().equals(choice.interactionId())
                && proof.previewDigest().equals(choice.preview().previewDigest())
                && proof.evidenceDigest().equals(BudgetIdentity.evidence(base));
    }

    Job job(Lease lease) {
        var r = lock(lease);
        var w = owned(r, lease, db.now());
        var base = lease.graph() == null ? null : input(r);
        Choose proof = null;
        if ("CHOOSE".equals(w.action())) {
            var choice = read(w.input(), Selection.class);
            proof = read(db.evidence(w.id()), Choose.class);
            // 已固化过的复核凭据缺失时不能重新采价或生成另一份请求。
            check(proof == null ? w.digest().equals(queuedDigest(r, w.action(), choice))
                    : matches(proof, choice, base), unavailable);
        }
        return new Job(read(r.planJson, Plan.class), w, base, proof);
    }

    /** 原始请求与摘要同事务固化，提交后才能发 HTTP。 */
    Lease freeze(Lease lease, StepRequest request, BudgetProjection.Details details) {
        var r = lock(lease);
        var w = owned(r, lease, db.now());
        check("STEP".equals(w.action()) && request.equals(BudgetIdentity.step(lease.operation(), lease.deadline(),
                read(r.planJson, Plan.class), request.state())), request_conflict);
        Object queued = lease.operation().stepId() == Step.FetchCandidates
                ? read(w.input(), Plan.class) : read(w.input(), String[].class);
        check(w.digest().equals(queuedDigest(r, w.action(), queued)), unavailable);
        one(db.freezeStep(w.id(), json(new StepTrail.Frozen(request, details)), request.operation().inputDigest()));
        return new Lease(lease.user(), lease.worker(), lease.binding(), request.operation(), null,
                lease.deadline(), lease.inspectFirst());
    }

    /** 只有查明原操作未执行，才可恢复原批次的派发权。 */
    void resumeDispatch(Lease lease, Inspection proof, boolean checked) {
        var r = lock(lease);
        var w = owned(r, lease, db.now());
        check("INSPECT".equals(w.phase()) && proof.status() == InspectionStatus.NOT_FOUND
                && lease.operation().equals(proof.operation()) && Objects.equals(lease.graph(), proof.graph())
                && checked == ("CHOOSE".equals(w.action()) && db.evidence(w.id()) != null), request_conflict);
        one(db.phase(w.id(), checked ? "CHECKED" : "RUNNING", w.retries(), lease.deadline()));
    }

    void failedWithoutExecution(Lease lease) {
        var r = lock(lease);
        long now = db.now();
        var w = owned(r, lease, now);
        one(db.phase(w.id(), "FAILED", w.retries(), null));
        r.status = FAILED;
        settle(r, now);
        ledger.publish(r, now, "failed");
    }

    /** 已核价的租约和请求绑定相同的最终摘要。原认领只能用于复核，不能再用于提交。 */
    public Optional<Checked> recheck(Lease lease, BudgetInput fresh) {
        var r = lock(lease);
        long now = db.now();
        var w = owned(r, lease, now);
        check("CHOOSE".equals(w.action()) && ("RUNNING".equals(w.phase()) || "INSPECT".equals(w.phase()))
                && db.evidence(w.id()) == null, request_conflict);
        if ("INSPECT".equals(w.phase())) one(db.phase(w.id(), "RUNNING", w.retries(), lease.deadline()));
        var selection = read(w.input(), Selection.class);
        var original = input(r);
        boolean changed = fresh != null && !BudgetReview.changedSources(original, fresh).isEmpty();
        if (fresh != null) {
            var at = java.time.Instant.ofEpochMilli(now);
            check(java.util.stream.Stream.of(original, fresh).flatMap(s -> s.roomPrices().stream())
                    .noneMatch(p -> java.time.Instant.parse(p.sampledAt()).isAfter(at)), invalid_request);
        }
        if (fresh == null || changed && r.refreshCount >= MAX_REFRESH) {
            // 复核发生在图调用之前。仅此窗口可重查，远端执行不明仍须隔离。
            r.epoch++;
            unbind(r);
            if (fresh == null && db.reviewLater(w.id(), Math.min(r.deadline, now + 5_000)) == 1) {
                r.status = RECONCILING;
                ledger.publish(r, now, "progress");
            } else {
                one(db.phase(w.id(), "FAILED", w.retries(), null));
                r.status = FAILED;
                settle(r, now);
                ledger.publish(r, now, "failed");
            }
            return Optional.empty();
        }
        if (changed) {
            one(db.invalidate(r.taskId, w.id()));
            one(db.phase(w.id(), "INVALIDATED", w.retries(), null));
            r.currentOperationId = id();
            r.refreshCount++;
            r.status = QUEUED;
            unbind(r);
            var refresh = new Refresh(selection.interruptId(), selection.interactionId(), fresh);
            ledger.work(r, "REFRESH", "refresh:" + r.refreshCount, refresh, null, null, null);
            ledger.publish(r, now, "progress");
            return Optional.empty();
        }
        var proof = new Choose(selection.interruptId(), selection.interactionId(),
                selection.preview().previewDigest(), instant(now), BudgetIdentity.evidence(fresh));
        var request = BudgetIdentity.resume(lease.operation(), lease.deadline(), lease.graph(), proof);
        one(db.checked(w.id(), json(proof), request.operation().inputDigest()));
        if (lease.inspectFirst()) one(db.phase(w.id(), "INSPECT", w.retries(), lease.deadline()));
        var checked = new Lease(lease.user(), lease.worker(), lease.binding(), request.operation(), lease.graph(),
                lease.deadline(), lease.inspectFirst());
        return Optional.of(new Checked(checked, request));
    }

    /** 接管不能直接再次调用。仅接收原操作的查证结果，来历不明时保持隔离。 */
    public Snapshot inspected(Lease lease, Inspection inspection, BudgetInput reviewed) {
        var r = lock(lease);
        long now = db.now();
        var w = owned(r, lease, now);
        check(inspection != null, request_conflict);
        check("INSPECT".equals(w.phase()) && inspection.operation().equals(lease.operation())
                && Objects.equals(inspection.graph(), lease.graph()), request_conflict);
        if (inspection.status() != InspectionStatus.FOUND
                || "CHOOSE".equals(w.action()) && db.evidence(w.id()) == null) {
            reconcile(r, w, now);
            return read(r.publicJson, Snapshot.class);
        }
        one(db.phase(w.id(), "RUNNING", w.retries(), lease.deadline()));
        return commit(r, w, inspection.result(), reviewed, now);
    }

    /** reviewed 只在第五步由 Java 提供。图回执不接受整份替换行程。 */
    public Snapshot accept(Lease lease, OperationResult result, BudgetInput reviewed) {
        var r = lock(lease);
        check(lease.operation().equals(result.operation()) && Objects.equals(lease.graph(), result.graph()),
                request_conflict);
        var w = db.work(r.taskId, result.operation().operationId());
        check(w != null, request_conflict);
        if (w.resultDigest() != null) {
            check(w.resultDigest().equals(digest(lease.worker(), lease.binding(), result, reviewed)), request_conflict);
            return read(r.publicJson, Snapshot.class);
        }
        long now = db.now();
        owned(r, lease, now);
        check(("CHOOSE".equals(w.action()) ? "CHECKED" : "RUNNING").equals(w.phase()), request_conflict);
        return commit(r, w, result, reviewed, now);
    }

    private Snapshot commit(Run r, Work w, OperationResult result, BudgetInput reviewed, long now) {
        check(operation(r, w).equals(result.operation()) && Objects.equals(graph(r), result.graph()), request_conflict);
        String hash = digest(r.workerId, r.pythonBinding, result, reviewed);
        check((result.outcome() instanceof StepDone done && done.delta() instanceof Stays) == (reviewed != null),
                invalid_request);
        one(db.finish(w.id(), "DONE", hash, json(result)));
        unbind(r);
        if (result.outcome() instanceof NoSolution) {
            settle(r, now);
            r.status = FAILED;
            ledger.publish(r, now, "failed");
        } else if (result.outcome() instanceof StepDone) {
            advance(r, w, result, reviewed, now);
        } else {
            budget(r, w, result, now);
        }
        return read(r.publicJson, Snapshot.class);
    }

    private void advance(Run r, Work w, OperationResult result, BudgetInput reviewed, long now) {
        Step next = Step.values()[result.operation().stepId().ordinal() + 1];
        if (next == Step.Budget) {
            check(read(r.planJson, Plan.class).equals(reviewed.plan()), invalid_request);
            checkSteps(r, reviewed);
            ledger.archive(r, reviewed);
        }
        r.currentOperationId = id();
        r.step = next.name();
        r.status = QUEUED;
        ledger.work(r, next == Step.Budget ? "START" : "STEP", r.step + ":1",
                List.of(w.id(), w.digest(), digest(result.outcome())), null, null, null);
        ledger.publish(r, now, "progress");
    }

    private void checkSteps(Run r, BudgetInput input) {
        var state = input.state();
        var results = db.steps(r.taskId);
        check(results.size() == 5, invalid_request);
        for (String json : results) {
            var delta = ((StepDone) read(json, OperationResult.class).outcome()).delta();
            if (delta instanceof Candidates c) {
                check(c.attractionIds().equals(state.attractions().stream().map(Attraction::id).toList())
                        && c.hotelIds().equals(state.hotels().stream().map(Hotel::id).toList()), invalid_request);
            } else if (delta instanceof TimedRoutes routes) {
                check(routes.conflictDay() == null && state.routes().equals(
                        routes.schedules().stream().map(Schedule::attractionIds).toList()), invalid_request);
            } else if (delta instanceof Weather weather) {
                check(weather.source().equals(state.weatherSource()) && weather.queriedAt().equals(state.queriedAt()),
                        invalid_request);
            } else if (delta instanceof Times times) check(times.starts().equals(input.starts()), invalid_request);
            else if (delta instanceof Stays stays) check(stays.stays().equals(state.stays()), invalid_request);
        }
    }

    private void budget(Run r, Work w, OperationResult result, long now) {
        var interrupted = result.outcome() instanceof Interrupted i ? i : null;
        var ready = result.outcome() instanceof Ready save ? save : null;
        var draft = ready != null ? ready.draft() : interrupted.draft();
        var choice = "CHOOSE".equals(w.action()) ? read(w.input(), Selection.class) : null;
        var change = choice == null ? null : choice.preview().change();
        boolean accepted = choice != null && change == null;
        boolean refresh = "REFRESH".equals(w.action());
        check(accepted == (ready != null && ready.reason() != SaveReason.within_estimate)
                && (!refresh || interrupted != null) && Objects.equals(change, draft.delta())
                && draft.revisionCount() == r.revisionCount + (change == null ? 0 : 1), invalid_request);
        var base = input(r);
        var next = BudgetReview.apply(base, change);
        if (refresh) {
            var command = read(w.input(), Refresh.class);
            next = command.snapshot();
            var old = read(db.draft(r), Draft.class);
            var sources = BudgetReview.changedSources(base, next);
            check(!sources.isEmpty() && !command.interruptId().equals(interrupted.interruptId())
                    && new RefreshDiff(r.draftVersion, old.estimate().totalCents(), sources).equals(interrupted.refresh())
                    && BudgetIdentity.resume(result.operation(), r.deadline, result.graph(), command)
                            .operation().equals(result.operation()), invalid_request);
        } else {
            check(interrupted == null || interrupted.refresh() == null, invalid_request);
            if (choice == null) {
                check("START".equals(w.action()) && BudgetIdentity.start(result.operation(), r.deadline,
                        result.graph(), base).operation().equals(result.operation()), invalid_request);
            } else {
                var proof = read(db.evidence(w.id()), Choose.class);
                check(matches(proof, choice, base)
                        && BudgetIdentity.resume(result.operation(), r.deadline, result.graph(), proof)
                                .operation().equals(result.operation()), invalid_request);
            }
        }
        check(BudgetIdentity.evidence(next).equals(draft.draftDigest()), invalid_request);
        BudgetReview.costs(next, draft.estimate());
        if (draft.draftVersion() == r.draftVersion) {
            var old = read(db.draft(r), Draft.class);
            check(accepted && old.draftDigest().equals(draft.draftDigest())
                    && old.estimate().equals(draft.estimate()), stale_draft);
        } else {
            check(!accepted && draft.draftVersion() == r.draftVersion + 1, stale_draft);
            if (change != null || refresh) ledger.archive(r, next);
            r.draftVersion++;
            r.revisionCount = draft.revisionCount();
            db.appendDraft(r, w.action(), draft.draftDigest(), json(draft), now);
        }
        r.checkpointId = result.checkpointId();
        settle(r, now);
        if (ready != null) {
            r.status = SAVING;
            r.step = "Save";
            r.frozenDigest = digest(r.taskId, r.userId, r.snapshotDigest, draft);
            ledger.publish(r, now, "progress");
            return;
        }
        var options = new ArrayList<Option>();
        var signed = new ArrayList<Signed>();
        for (var preview : interrupted.options()) {
            var c = preview.change();
            check(BudgetIdentity.preview(result.operation(), result.graph(), draft.draftDigest(), c)
                    .equals(preview.previewDigest()), invalid_request);
            BudgetReview.apply(next, c);
            String optionId = id();
            signed.add(new Signed(optionId, preview));
            options.add(new Option(optionId, c, draft.estimate().totalCents() - (c == null ? 0 : c.savingsCents()),
                    interrupted.reason() == WaitReason.price_changed ? "确认更新后的估算"
                            : c == null ? "接受当前估算" : BudgetReview.describe(next, c)));
        }
        r.status = interrupted.reason() == WaitReason.over_budget ? WAITING_CHOICE : WAITING_FINAL;
        r.interactionId = id();
        r.waitingSince = now;
        r.expiresAt = Math.min(r.departureEnd, now + Math.min(ROUND, TOTAL_WAIT - r.waitedMs));
        db.open(r, interrupted.reason().name(), json(signed), interrupted.interruptId());
        ledger.publish(r, now, "choice_required", interrupted, options);
    }
}
