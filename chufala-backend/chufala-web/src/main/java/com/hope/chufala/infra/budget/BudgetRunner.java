package com.hope.chufala.infra.budget;

import com.hope.chufala.agent.node.BudgetProjection;
import com.hope.chufala.infra.budget.PlanWorkers.Lease;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.model.dto.budget.BudgetContract.Step;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;

/** 一次执行一个节点。取证、推理和工具查询均不持有任务行锁。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BudgetRunner {
    private final PlanWorkers workers;
    private final PlanRunMapper db;
    private final BudgetProjection projection;
    private final BudgetGraphClient graph;
    private final ConcurrentMap<String, AtomicReference<Lease>> active = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeat = Executors.newScheduledThreadPool(2);

    @PreDestroy void close() { heartbeat.shutdownNow(); }

    public void stop(String task) {
        var current = active.get(task);
        if (current != null) graph.stop(current.get());
    }

    private void renew(AtomicReference<Lease> current) {
        var before = current.get();
        try {
            workers.renew(before);
        } catch (RuntimeException lost) {
            if (current.get() == before) graph.stop(before);
        }
    }

    void run(PlanRunMapper.Key key, String worker, String binding) {
        var claimed = workers.claim(key, worker, binding);
        if (claimed.isEmpty()) return;
        var current = new AtomicReference<>(claimed.get());
        active.put(key.taskId(), current);
        var renewal = heartbeat.scheduleAtFixedRate(() -> renew(current), 15, 15, TimeUnit.SECONDS);
        boolean pending = claimed.get().inspectFirst();
        try {
            var job = workers.job(current.get());
            StepTrail trail = null;
            Object request;
            var lease = current.get();
            if ("STEP".equals(job.work().action())) {
                trail = StepTrail.load(db, key.taskId(), job.plan(), lease.operation().stepId());
                if (trail.pending == null) {
                    var source = lease.operation().stepId() == Step.FetchCandidates
                            ? projection.fetch(job.plan()) : new BudgetProjection.Source(trail.state, null);
                    var step = BudgetIdentity.step(lease.operation(), lease.deadline(), job.plan(), source.state());
                    current.set(workers.freeze(lease, step, source.details()));
                    request = step;
                } else {
                    check(lease.inspectFirst() && trail.pending.deadlineEpochMs() == lease.deadline(), unavailable);
                    request = BudgetIdentity.step(lease.operation(), lease.deadline(), job.plan(), trail.pending.state());
                }
            } else if ("CHOOSE".equals(job.work().action()) && job.proof() == null) {
                BudgetInput fresh;
                try {
                    fresh = projection.refresh(job.input());
                } catch (RuntimeException unavailable) {
                    fresh = null;
                }
                var checked = workers.recheck(lease, fresh);
                if (checked.isEmpty()) return;
                current.set(checked.get().lease());
                request = checked.get().request();
            } else {
                request = switch (job.work().action()) {
                    case "START" -> BudgetIdentity.start(lease.operation(), lease.deadline(), lease.graph(), job.input());
                    case "REFRESH" -> BudgetIdentity.resume(lease.operation(), lease.deadline(), lease.graph(),
                            read(job.work().input(), Refresh.class));
                    case "CHOOSE" -> BudgetIdentity.resume(lease.operation(), lease.deadline(), lease.graph(), job.proof());
                    default -> throw new PlanConflict(unavailable);
                };
            }
            lease = current.get();
            Operation op = request instanceof StepRequest step ? step.operation()
                    : request instanceof StartRequest start ? start.operation() : ((ResumeRequest) request).operation();
            check(op.equals(lease.operation()), unavailable);
            if (lease.inspectFirst()) {
                var proof = graph.inspect(lease);
                if (proof.status() != InspectionStatus.NOT_FOUND) {
                    var reviewed = review(request, proof.result(), trail);
                    workers.inspected(lease, proof, reviewed);
                    return;
                }
                // 整个图库丢失同样会返回 NOT_FOUND。空库不能重做可能已计费的选点。
                // 前五步回查上一笔已入账操作，非空图的父链由 inspect 在锁内核对。
                verifyPrevious(lease, trail, job.plan());
                workers.resumeDispatch(lease, proof, "CHOOSE".equals(job.work().action()));
            }
            workers.renew(lease);
            pending = true;
            OperationResult result;
            try {
                result = graph.execute(lease, request);
            } catch (IOException lost) {
                // 包括超时和响应解码错误。这里只允许读回，绝不重发写请求。
                var proof = graph.inspect(lease);
                if (lost instanceof BudgetGraphClient.ServiceUnavailable
                        && proof.status() == InspectionStatus.NOT_FOUND) {
                    // 503 也可能来自模型丢响应，必须先排除 UNKNOWN 和父凭据丢失。
                    verifyPrevious(lease, trail, job.plan());
                    workers.failedWithoutExecution(lease);
                    return;
                }
                if (proof.status() != InspectionStatus.FOUND) {
                    workers.uncertain(lease);
                    graph.stop(lease);
                    return;
                }
                result = proof.result();
            }
            check(op.equals(result.operation()) && Objects.equals(lease.graph(), result.graph()), request_conflict);
            workers.accept(lease, result, review(request, result, trail));
        } catch (Exception failure) {
            var lease = current.get();
            log.warn("budget op={} step={} failure={}", lease.operation().operationId().substring(0, 8),
                    lease.operation().stepId(), failure.getClass().getSimpleName());
            try {
                if (pending) workers.uncertain(lease);
                else workers.failedWithoutExecution(lease);
            } catch (PlanConflict fenced) {
                // 已取消、过期、提交或被接管，原持有者已失去写权。
            }
            if (pending) graph.stop(lease);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            renewal.cancel(false);
            active.remove(key.taskId(), current);
        }
    }

    private void verifyPrevious(Lease lease, StepTrail trail, Plan plan) throws IOException, InterruptedException {
        if (lease.operation().stepId() == Step.FetchCandidates) return;
        if (lease.graph() != null && lease.graph().baseDraftVersion() > 0) return;
        if (trail == null) trail = StepTrail.load(db, lease.operation().taskId(), plan, Step.Budget);
        var previous = trail.previous;
        check(previous != null, unavailable);
        var op = previous.operation();
        var current = new Operation(op.taskId(), op.workflowVersion(), op.schemaVersion(), op.graphRevision(),
                lease.operation().epoch(), op.operationId(), op.stepId(), op.inputDigest());
        var prior = new Lease(lease.user(), lease.worker(), lease.binding(), current, null, lease.deadline(), true);
        var receipt = graph.inspect(prior);
        check(receipt.status() == InspectionStatus.FOUND && receipt.result().equals(
                new OperationResult(current, null, null, previous.usage(), previous.outcome())), unavailable);
    }

    private BudgetInput review(Object request, OperationResult result, StepTrail trail) {
        if (!(request instanceof StepRequest step) || result == null
                || !(result.outcome() instanceof StepDone done)) return null;
        var next = BudgetProjection.advance(step, done.delta());
        return done.delta() instanceof Stays ? projection.initial(step.plan(), next, trail.times) : null;
    }
}
