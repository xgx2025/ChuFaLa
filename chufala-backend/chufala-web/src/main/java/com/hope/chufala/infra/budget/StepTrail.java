package com.hope.chufala.infra.budget;

import com.hope.chufala.agent.node.BudgetProjection;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.model.dto.budget.BudgetContract.Step;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;

import java.util.EnumMap;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.unavailable;

/** 交叉核对原请求、返回、顺序与下一步状态。旧排队摘要不能用作内部请求。 */
final class StepTrail {
    record Frozen(StepRequest request, BudgetProjection.Details details) {}

    State state;
    BudgetProjection.Details details;
    TimedRoutes routes;
    Times times;
    StepRequest pending;
    OperationResult previous;

    static StepTrail load(PlanRunMapper db, String task, Plan plan, Step current) {
        var rows = new EnumMap<Step, PlanRunMapper.StepRecord>(Step.class);
        for (var row : db.frozenSteps(task)) {
            var op = read(row.input(), Frozen.class).request().operation();
            check(rows.put(op.stepId(), row) == null && task.equals(op.taskId())
                    && row.id().equals(op.operationId()) && row.digest().equals(op.inputDigest()), unavailable);
        }
        var trail = new StepTrail();
        for (var step : Step.values()) {
            if (step == current && !rows.containsKey(step)) break;
            var row = rows.remove(step);
            check(row != null, unavailable);
            var frozen = read(row.input(), Frozen.class);
            var req = frozen.request();
            if (step == Step.FetchCandidates) {
                trail.details = frozen.details();
                trail.state = req.state();
                check(trail.details != null, unavailable);
            }
            check(BudgetIdentity.step(req.operation(), req.deadlineEpochMs(), plan, trail.state).equals(req),
                    unavailable);
            if (step == current) {
                check(row.result() == null, unavailable);
                trail.pending = req;
                break;
            }
            var result = read(row.result(), OperationResult.class);
            check(result != null && result.operation().equals(BudgetIdentity.step(result.operation(),
                    req.deadlineEpochMs(), plan, trail.state).operation())
                    && row.id().equals(result.operation().operationId()) && task.equals(result.operation().taskId())
                    && result.operation().stepId() == step && result.operation().epoch() >= req.operation().epoch(),
                    unavailable);
            var delta = ((StepDone) result.outcome()).delta();
            trail.previous = result;
            trail.state = BudgetProjection.advance(req, delta);
            if (delta instanceof TimedRoutes t) trail.routes = t;
            if (delta instanceof Times t) trail.times = t;
        }
        check(rows.isEmpty(), unavailable);
        return trail;
    }
}
