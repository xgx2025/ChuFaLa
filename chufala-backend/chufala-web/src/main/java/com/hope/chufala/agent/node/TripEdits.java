package com.hope.chufala.agent.node;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IPlanHistoryService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 手动编辑仅接收景点编号与停留时长。预览不落库，确认时按原行程加锁并重新核算。 */
@Service
@RequiredArgsConstructor
public class TripEdits {
    private final IPlanHistoryService history;
    private final PlanHistoryMapper plans;
    private final IAttractionService places;
    private final ObjectMapper json;

    public record Stop(String id, Integer minutes) {}
    public record Edit(int baseVersion, List<String> lockedIds, List<List<Stop>> days,
                       String requestId, String fingerprint, Boolean confirmed) {}
    public record Preview(String requestId, String fingerprint, TravelItineraryVO plan) {}
    public record Option(String id, String name, int minutes) {}

    public List<Option> options(long user, long plan) {
        var trip = history.queryPlanResult(plan, user);
        return places.queryAttractionByCity(trip.getDestination()).stream()
                .filter(p -> p.getId() != null && p.getName() != null && !p.getName().isBlank())
                .map(p -> new Option(p.getId(), p.getName(), TripTiming.duration(p))).toList();
    }

    public Preview preview(long user, long plan, Edit edit) {
        var trip = project(user, plan, edit);
        return new Preview(UUID.randomUUID().toString(), fingerprint(trip), trip);
    }

    @Transactional
    public TravelItineraryVO confirm(long user, long plan, Edit edit) {
        if (!Boolean.TRUE.equals(edit.confirmed()) || edit.requestId() == null
                || !UUID.fromString(edit.requestId()).toString().equals(edit.requestId()) || edit.fingerprint() == null)
            throw new IllegalArgumentException("请先核对预览并确认保存");
        if (plans.lockPlan(plan, user) == null) throw new ResourceNotFoundException("行程不存在");
        var previous = plans.editedVersion(plan, edit.requestId());
        if (previous != null) {
            if (previous != edit.baseVersion() + 1) throw new TripAdjustments.Conflict();
            return history.queryVersion(plan, user, previous);
        }
        var trip = project(user, plan, edit);
        if (!fingerprint(trip).equals(edit.fingerprint())) throw new TripAdjustments.Conflict();
        trip.setVersion(edit.baseVersion() + 1);
        try {
            plans.append(plan, trip.getVersion(), edit.requestId(), "edit", edit.baseVersion(), json.writeValueAsString(trip));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法保存行程", ex);
        }
        return trip;
    }

    private String fingerprint(TravelItineraryVO trip) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(trip)));
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("无法核对预览", ex);
        }
    }

    private TravelItineraryVO project(long user, long plan, Edit edit) {
        var trip = history.queryPlanResult(plan, user);
        if (!Objects.equals(trip.getVersion(), edit.baseVersion())) throw new TripAdjustments.Conflict();
        var info = trip.getPlanning();
        var days = trip.getDailySchedules();
        if (info == null || !"python-v2".equals(info.workflow()) || info.constraints() == null
                || trip.getBudgetSummary() == null || trip.getBudgetSummary().getBreakdown() == null
                || days == null || edit.days() == null || days.size() != edit.days().size()
                || !Objects.equals(trip.getDayNum(), days.size()) || edit.lockedIds() == null)
            throw new IllegalArgumentException("需要完整的行程时间表和原始天数");
        var options = new HashMap<String, AttractionInfoVO>();
        for (var place : places.queryAttractionByCity(trip.getDestination())) options.put(place.getId(), place);
        var used = new HashSet<String>();
        var names = new HashSet<String>();
        var locked = new HashSet<>(edit.lockedIds());
        for (int i = 0; i < days.size(); i++) {
            var day = days.get(i);
            var requested = edit.days().get(i);
            if (day == null || day.getActivities() == null || day.getDay() != i + 1
                    || requested == null || requested.isEmpty() || requested.size() > 6)
                throw new IllegalArgumentException("每日需安排 1 至 6 个景点");
            var fixed = new HashMap<String, Integer>();
            var lengths = new HashMap<String, Integer>();
            for (var original : day.getActivities()) {
                if (original.getVisit() == null) throw new IllegalArgumentException("原行程缺少时间表");
                if (locked.remove(original.getId())) {
                    fixed.put(original.getId(), TripTiming.start(original));
                    lengths.put(original.getId(), original.getVisit().minutes());
                }
            }
            var stops = new ArrayList<AttractionInfoVO>();
            for (var choice : requested) {
                var source = choice == null ? null : options.get(choice.id());
                if (source == null || source.getName() == null || choice.id() == null || choice.id().isBlank())
                    throw new IllegalArgumentException("有景点已不在目的地候选中");
                if (!used.add(choice.id())) throw new IllegalArgumentException("行程中有重复景点，请检查跨天安排");
                names.add(source.getName());
                var minutes = choice.minutes();
                if (minutes == null || minutes < 1 || minutes > 720)
                    throw new IllegalArgumentException("停留时间应为 1 至 720 分钟");
                if (lengths.containsKey(choice.id()) && !minutes.equals(lengths.remove(choice.id())))
                    throw new IllegalArgumentException("不能改变已锁定景点的停留时间");
                var stop = new AttractionInfoVO();
                stop.setId(choice.id());
                stop.setOtherInfo(source);
                if (source.getLongitude() != null && source.getLatitude() != null)
                    stop.setPosition(new Double[]{source.getLongitude(), source.getLatitude()});
                day.getActivities().stream().filter(a -> choice.id().equals(a.getId())).findFirst()
                        .ifPresent(a -> stop.setTip(a.getTip()));
                if (TripTiming.duration(source) != minutes)
                    stop.setVisit(new AttractionInfoVO.Visit(null, null, minutes, "手动设置", null, null, 0));
                stops.add(stop);
            }
            if (!lengths.isEmpty()) throw new IllegalArgumentException("不能移除已锁定景点或移至其他日期");
            TripTiming.project(stops, info.constraints(), fixed);
            day.setActivities(stops);
        }
        if (!locked.isEmpty()) throw new IllegalArgumentException("锁定项与行程不符");
        if (!names.containsAll(info.constraints().mustVisit())) throw new IllegalArgumentException("请保留全部必去景点");
        TripAdjustments.recalculate(trip);
        return trip;
    }
}
