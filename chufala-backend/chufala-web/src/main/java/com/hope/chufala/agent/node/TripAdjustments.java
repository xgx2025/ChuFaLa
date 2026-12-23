package com.hope.chufala.agent.node;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IPlanHistoryService;
import java.io.IOException;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 雨天调整只接收站点编号。确认、拒绝和撤销没有模型工具入口。 */
@Service
@RequiredArgsConstructor
public class TripAdjustments {
    private final IPlanHistoryService history;
    private final PlanHistoryMapper plans;
    private final IAttractionService places;
    private final PythonPlanClient python;
    private final ObjectMapper json;

    public record Selection(String planId, Integer baseVersion, List<String> lockedIds) {}
    public record Decision(String status, Integer version, TravelItineraryVO plan) {}
    public static class Conflict extends RuntimeException {}

    private static TripProposal.View view(TravelItineraryVO trip, DailyScheduleVO day) {
        var stops = day.getActivities().stream().map(p -> new TripProposal.Stop(p.getId(), p.getName(),
                p.getVisit().start(), p.getVisit().end(), p.getDistance(), p.getVisit().transitMinutes(),
                p.getVisit().restMinutes(), p.getPrice())).toList();
        var hotels = day.getRecommendHotels() == null ? List.<String>of()
                : day.getRecommendHotels().stream().map(HotelInfoVO::getName).toList();
        return new TripProposal.View(stops, hotels, trip.getBudgetSummary().getTotal(), trip.getBudgetSummary().getMissing());
    }

    public TripProposal propose(long user, long message, Selection selection, int number) throws IOException, InterruptedException {
        if (selection == null || selection.planId() == null || selection.planId().isBlank())
            throw new PlanConstraintException("请先在规划页选择要调整的行程");
        long plan = Long.parseLong(selection.planId());
        var trip = history.queryPlanResult(plan,user);
        if (selection.baseVersion() != null && !selection.baseVersion().equals(trip.getVersion()))
            throw new PlanConstraintException("行程已更新，请重新打开最新版并比较");
        if (trip.getPlanning() == null || !"python-v2".equals(trip.getPlanning().workflow())
                || number < 1 || number > 14 || trip.getDayNum() == null || number > trip.getDayNum()
                || trip.getDailySchedules() == null || trip.getDailySchedules().size() < number
                || trip.getDailySchedules().stream().anyMatch(d -> d == null || d.getActivities() == null)
                || trip.getDailySchedules().get(number - 1).getDay() != number
                || trip.getPlanning().constraints() == null || trip.getBudgetSummary() == null
                || trip.getBudgetSummary().getBreakdown() == null)
            throw new PlanConstraintException("此行程没有第" + number + "天的完整时间表，无法确定上午范围，原行程已保留");
        var dayPlan = trip.getDailySchedules().get(number - 1);
        var route = dayPlan.getActivities();
        var rules = trip.getPlanning().constraints();
        var used = trip.getDailySchedules().stream().flatMap(day -> day.getActivities().stream())
                .map(AttractionInfoVO::getId).toList();
        var locked = new HashSet<>(selection.lockedIds() == null ? List.<String>of() : selection.lockedIds());
        if (!used.containsAll(locked)) throw new PlanConstraintException("锁定项不在当前版本中，请重新选择");
        var targets = new HashSet<String>();
        Map<String,Integer> starts = new HashMap<>();
        for (var stop : route) {
            if (stop.getVisit() == null) throw new PlanConstraintException("缺少时间信息，请先核实上午行程");
            starts.put(stop.getId(), TripTiming.start(stop));
            if (TripTiming.start(stop) < 720 && TripTiming.start(stop) + stop.getVisit().minutes() > 720
                    && "outdoor".equals(TripTiming.setting(stop)))
                throw new PlanConstraintException(stop.getName() + " 跨过中午，请先确认是否允许调整下午时段");
            if (TripTiming.start(stop) < 720 && "outdoor".equals(TripTiming.setting(stop))) {
                if (rules.mustVisit().contains(stop.getName()) || locked.contains(stop.getId()))
                    throw new PlanConstraintException(stop.getName() + " 是必去或已锁定景点。请决定是否解除锁定，当前行程未改");
                targets.add(stop.getId());
            } else locked.add(stop.getId());
        }
        if (targets.isEmpty()) throw new PlanConstraintException("第" + number + "天上午未找到明确的室外景点，请核实场所类型");
        var options = places.queryAttractionByCity(trip.getDestination()).stream()
                .filter(p -> p.getId() != null && p.getName() != null && !p.getName().isBlank()
                        && !used.contains(p.getId()) && !rules.avoid().contains(p.getName())
                        && "indoor".equals(TripTiming.setting(p)))
                .collect(Collectors.toMap(AttractionInfoVO::getId, p -> p, (a,b) -> a, LinkedHashMap::new));
        var request = new PythonPlanClient.Change(trip.getPlanId(),trip.getVersion(),number,"rain-morning-outdoor",
                route.stream().map(PythonPlanClient::candidate).toList(),starts,List.copyOf(locked),used,
                options.values().stream().map(PythonPlanClient::candidate).toList(),rules);
        var answer = python.propose(request);
        if ("conflict".equals(answer.reason()))
            throw new PlanConstraintException("没有能在上午游览完且不影响其他安排的室内候选，请决定是否放宽时段");
        if (!"ready".equals(answer.reason()) || answer.ids().size() != route.size()
                || new HashSet<>(answer.ids()).size() != route.size()) throw new IllegalStateException("提案范围无效");

        var before = view(trip, dayPlan);
        var fixed = new HashMap<>(starts);
        var changed = new ArrayList<AttractionInfoVO>();
        for (int i = 0; i < route.size(); i++) {
            var old = route.get(i);
            var id = answer.ids().get(i);
            if (!targets.contains(old.getId())) {
                if (!old.getId().equals(id)) throw new IllegalStateException("锁定项被修改");
                changed.add(old);
                continue;
            }
            fixed.remove(old.getId());
            var source = options.get(id);
            if (source == null) throw new IllegalStateException("提案包含无效景点");
            var replacement = new AttractionInfoVO();
            replacement.setId(id);
            replacement.setOtherInfo(source);
            if (source.getLongitude() != null && source.getLatitude() != null)
                replacement.setPosition(new Double[]{source.getLongitude(),source.getLatitude()});
            replacement.setTip("按你提供的雨天情况改为室内参观，出发前请核实开放时间");
            changed.add(replacement);
        }
        TripTiming.project(changed,rules,fixed);
        if (changed.stream().anyMatch(p -> !fixed.containsKey(p.getId())
                && TripTiming.start(p) + p.getVisit().minutes() > 720)) throw new IllegalStateException("超出上午范围");
        dayPlan.setActivities(changed);
        recalculate(trip);
        var diff = new TripProposal.Diff(number, before, view(trip, dayPlan));
        String id = UUID.randomUUID().toString();
        plans.propose(id,plan,user,message,trip.getVersion(),json.writeValueAsString(diff),json.writeValueAsString(trip));
        return new TripProposal(id,trip.getPlanId(),trip.getVersion(),"PENDING",null,null,diff);
    }

    // 不提供其他酒店候选，避免预算核算改动已选住宿。
    static void recalculate(TravelItineraryVO trip) {
        var input = new UserPlanDTO(trip.getDestination(),trip.getPeople(), LocalDate.parse(trip.getStartDate()),
                trip.getDayNum(),trip.getPlanning().preferences(),trip.getBudget(),trip.getRoomCount(),
                LocalDate.parse(trip.getCheckIn()),LocalDate.parse(trip.getCheckOut()),trip.getPlanning().constraints());
        var estimates = trip.getBudgetSummary().getBreakdown().stream()
                .filter(b -> List.of("交通费用","餐饮费用").contains(b.getCategory()))
                .map(b -> new TripBudget.TravelBudget.Budget(b.getCategory(), b.getAmount())).toList();
        var state = new TravelPlanState(Map.of(TravelPlanState.USER_PLAN,input,TravelPlanState.ITINERARY_SKELETON,trip));
        trip.setBudgetSummary(TripBudget.calculate(state,new TripBudget.TravelBudget(estimates)));
        TripTiming.describe(trip);
    }

    private TravelItineraryVO read(String value, int version) {
        try {
            var trip = json.readValue(value, TravelItineraryVO.class);
            trip.setVersion(version);
            return trip;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("行程版本无效",e);
        }
    }

    @Transactional
    public Decision decide(long user, long plan, String id, String action, JsonNode body) {
        if (!Set.of("confirm","reject","undo").contains(action) || body == null || !body.isObject()
                || !body.path("confirmed").isBoolean() || !body.path("confirmed").booleanValue()
                || !body.path("baseVersion").isInt()) throw new IllegalArgumentException("请明确确认操作及版本");
        if (plans.lockPlan(plan,user) == null) throw new ResourceNotFoundException("行程不存在");
        var draft = plans.lockDraft(id,plan,user);
        if (draft == null) throw new ResourceNotFoundException("提案不存在");
        boolean undo = "undo".equals(action);
        Integer expected = undo ? draft.appliedVersion() : Integer.valueOf(draft.baseVersion());
        if (!Objects.equals(expected,body.path("baseVersion").intValue())) throw new Conflict();
        if ("reject".equals(action)) {
            if (draft.appliedVersion() != null) throw new Conflict();
            if ("PENDING".equals(draft.status())) plans.decide(id,"REJECTED",null,null);
            return new Decision("REJECTED",null,null);
        }
        Integer previous = undo ? draft.undoneVersion() : draft.appliedVersion();
        String status = undo ? "UNDONE" : "APPLIED";
        if (previous != null) return new Decision(status,previous,read(plans.snapshot(plan,previous),previous));
        if (!(undo ? "APPLIED" : "PENDING").equals(draft.status())) throw new Conflict();
        var current = history.queryPlanResult(plan,user);
        if (!expected.equals(current.getVersion())) throw new Conflict();
        int next = expected + 1;
        var updated = undo && draft.baseVersion() == 1
                ? plans.selectById(plan).getPlanResult()
                : read(undo ? plans.snapshot(plan,draft.baseVersion()) : plans.proposed(id),next);
        if (undo && draft.baseVersion() == 1) {
            updated.setPlanId(current.getPlanId());
            updated.setDestination(current.getDestination());
            updated.setStartDate(current.getStartDate());
            updated.setPeople(current.getPeople());
            updated.setDayNum(current.getDayNum());
            updated.setBudget(current.getBudget());
        }
        updated.setVersion(next);
        try {
            plans.append(plan,next,id,action,draft.baseVersion(),json.writeValueAsString(updated));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存行程版本",e);
        }
        if (plans.decide(id,status,undo ? draft.appliedVersion() : next,undo ? next : null) != 1)
            throw new IllegalStateException("更新提案失败");
        return new Decision(status,next,updated);
    }
}
