package com.hope.chufala.infra.budget;

import com.hope.chufala.agent.node.BudgetProjection;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.mapper.PlanRunMapper.Seal;
import com.hope.chufala.model.dto.budget.BudgetContract.Step;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.Status;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IPlanHistoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Arrays;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;

/** 每次先锁定封存记录并读取任务历史。插入、核对正式第一版、完成事件共用一个本地事务。 */
@Service
@RequiredArgsConstructor
@Transactional
public class PlanSaving {
    private final PlanRunMapper db;
    private final RunLedger ledger;
    private final IPlanHistoryService history;

    /** 排除图片、排版说明、回填 ID 与占比等展示字段。按日保留顺序、时段、天气来源和费用依据。 */
    private static String businessDigest(TravelItineraryVO trip) {
        var info = trip.getPlanning();
        var budget = trip.getBudgetSummary();
        var days = trip.getDailySchedules().stream().map(day -> Arrays.asList(
                day.getDay(), day.getWeatherDate(), day.getWeather(), day.getTemperature(),
                day.getWeatherQueriedAt(), day.getWeatherSource(),
                day.getActivities().stream().map(a -> Arrays.asList(a.getId(), a.getName(), a.getVisit(),
                        a.getOpenTime(), a.getPosition(), a.getPrice())).toList(),
                day.getRecommendHotels() == null ? null : day.getRecommendHotels().stream()
                        .map(h -> Arrays.asList(h.getId(), h.getName(), h.getPrice())).toList())).toList();
        return digest(info.workflow(), info.model(), info.prompt(), info.preferences(), info.constraints(),
                info.repairs(), info.ranges(), days, budget.getRoomNights(), budget.getMissing(), budget.getTotal(),
                budget.getOverBudget().movePointRight(2).longValueExact(), budget.getBreakdown().stream()
                        .map(i -> Arrays.asList(i.getCategory(), i.getAmount())).toList());
    }

    public long save(Seal seal) {
        var r = ledger.lock(seal.userId(), seal.taskId());
        check((r.status == Status.SAVING || r.status == Status.COMPLETED) && r.epoch == seal.epoch()
                && r.frozenDigest != null && r.frozenDigest.equals(seal.frozenDigest()), request_conflict);
        var input = read(db.input(r.taskId, r.snapshotDigest), BudgetInput.class);
        var result = read(db.result(r.taskId, r.currentOperationId), OperationResult.class);
        check(result != null && result.outcome() instanceof Ready && r.taskId.equals(result.operation().taskId())
                && r.currentOperationId.equals(result.operation().operationId()) && result.operation().epoch() == r.epoch
                && r.checkpointId.equals(result.checkpointId()) && r.threadId.equals(result.graph().threadId())
                && r.graphGeneration == result.graph().graphGeneration(), unavailable);
        var draft = ((Ready) result.outcome()).draft();
        var archived = read(db.draft(r), Draft.class);
        check(digest(input).equals(r.snapshotDigest) && input.plan().equals(read(r.planJson, Plan.class))
                && digest(r.taskId, r.userId, r.snapshotDigest, draft).equals(r.frozenDigest)
                && draft.draftVersion() == r.draftVersion && draft.revisionCount() == r.revisionCount
                && draft.draftDigest().equals(BudgetIdentity.evidence(input))
                && archived.draftDigest().equals(draft.draftDigest()) && archived.estimate().equals(draft.estimate()),
                unavailable);
        BudgetReview.costs(input, draft.estimate());
        var trail = StepTrail.load(db, r.taskId, input.plan(), Step.Budget);
        var expected = BudgetProjection.finish(input, draft, trail.routes, trail.details);
        Long id = db.history(r.taskId, r.userId);
        if (id == null) {
            check(r.status == Status.SAVING && r.planId == null, unavailable);
            history.addHistory(r.taskId, r.userId, LocalDateTime.ofInstant(Instant.ofEpochMilli(db.now()), ZONE),
                    expected.form(), expected.summary(), expected.trip());
            id = db.history(r.taskId, r.userId);
        }
        check(id != null && (r.planId == null || r.planId.equals(id)), unavailable);
        var original = history.queryVersion(id, r.userId, 1);
        var form = expected.form();
        check(original.getVersion() == 1 && id.toString().equals(original.getPlanId())
                && form.getDestination().equals(original.getDestination())
                && form.getStartDate().toString().equals(original.getStartDate())
                && form.getPeople().equals(original.getPeople()) && form.getDayNum().equals(original.getDayNum())
                && form.getBudget().equals(original.getBudget())
                && Objects.equals(original.getRoomCount(), form.getRoomCount())
                && input.plan().checkIn().equals(original.getCheckIn()) && input.plan().checkOut().equals(original.getCheckOut())
                && businessDigest(expected.trip()).equals(businessDigest(original)), unavailable);
        if (r.status == Status.SAVING) {
            r.status = Status.COMPLETED;
            r.planId = id;
            ledger.publish(r, db.now(), "complete");
        }
        return id;
    }

    public void quarantine(Seal seal) {
        var r = ledger.lock(seal.userId(), seal.taskId());
        if (r.status == Status.SAVING && r.epoch == seal.epoch() && Objects.equals(r.frozenDigest, seal.frozenDigest())) {
            r.status = Status.RECONCILING;
            r.epoch++;
            ledger.publish(r, db.now(), "progress");
        }
    }
}
