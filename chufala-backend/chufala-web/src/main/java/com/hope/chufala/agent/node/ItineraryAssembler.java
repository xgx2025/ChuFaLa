package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

final class ItineraryAssembler {
    private ItineraryAssembler() {}

    static Map<String, Object> assemble(TravelPlanState state, PlanVo response) {
        UserPlanDTO userPlan = state.userPlan();
        var candidates = new LinkedHashMap<String, AttractionInfoVO>();
        for (var a : state.candidateAttractions()) candidates.put(a.getId(), a);
        if (candidates.isEmpty()) throw new PlanConstraintException("目的地暂无开放景点");
        if (candidates.size() < userPlan.getDayNum()) throw new PlanConstraintException("开放景点不足以安排每日不重复的路线");
        if (response == null || response.getSchedules() == null
                || response.getSchedules().size() != userPlan.getDayNum()) {
            throw new PlanConstraintException("未能安排完整的" + userPlan.getDayNum() + "天行程");
        }
        var days = new ArrayList<DailyScheduleVO>();
        var used = new HashSet<String>();
        var summary = new StringBuilder();
        for (var schedule : response.getSchedules()) {
            if (schedule == null || schedule.getAttractionIds() == null || schedule.getAttractionIds().isEmpty()
                    || schedule.getAttractionIds().size() > 6) {
                throw new PlanConstraintException("每日需安排1至6个景点");
            }
            var day = new DailyScheduleVO();
            day.setDay(days.size() + 1);
            var activities = new ArrayList<AttractionInfoVO>();
            int earliest = 0;
            for (String id : schedule.getAttractionIds()) {
                var source = candidates.get(id);
                if (source == null || id == null || id.isBlank() || source.getName() == null || source.getName().isBlank()) {
                    throw new PlanConstraintException("景点不在本次候选内或资料不全");
                }
                if (!used.add(id)) throw new PlanConstraintException("行程中有重复景点");
                earliest = nextSlot(source.getOpenTime(), earliest);
                var activity = new AttractionInfoVO();
                activity.setId(id);
                activity.setOtherInfo(source);
                List<String> tips = schedule.getTips();
                String tip = tips != null && tips.size() > activities.size() ? tips.get(activities.size()) : null;
                activity.setTip(tip == null ? "" : tip.substring(0, Math.min(300, tip.length())));
                activities.add(activity);
            }
            day.setActivities(activities);
            days.add(day);
            summary.append("第").append(day.getDay()).append("天 ")
                    .append(activities.stream().map(AttractionInfoVO::getName).toList()).append("\n");
        }
        var itinerary = new TravelItineraryVO();
        itinerary.setDailySchedules(days);
        return Map.of(TravelPlanState.MASTER_PLAN, summary.toString(), TravelPlanState.ITINERARY_SKELETON, itinerary);
    }

    static final Pattern HOURS = Pattern.compile(
            "(?<![0-9])([01]?[0-9]|2[0-3]):([0-5][0-9]) *[-~至—] *([01]?[0-9]|2[0-3]|24):([0-5][0-9])");

    // 只验证按顺序能否找到开放时段，不推断未知的游览时长或节假日安排。
    static int nextSlot(String hours, int earliest) {
        if (hours == null || hours.contains("闭") || hours.contains("暂停") || hours.contains("不开放")) {
            throw new PlanConstraintException("景点未开放或开放时间不明确");
        }
        if (hours.contains("全天") || hours.contains("24小时")) return earliest;
        var matcher = HOURS.matcher(hours);
        while (matcher.find()) {
            int open = Integer.parseInt(matcher.group(1)) * 60 + Integer.parseInt(matcher.group(2));
            int close = Integer.parseInt(matcher.group(3)) * 60 + Integer.parseInt(matcher.group(4));
            if (close <= 1440 && Math.max(earliest, open) < close) return Math.max(earliest, open);
        }
        throw new PlanConstraintException("景点开放时间缺失或与游览顺序冲突");
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PlanVo implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        /** 逐日安排 */
        private List<PlanVo.Schedule> schedules;

        /** 单日安排：景点 ID 与对应游玩提示 */
        @Data
        @NoArgsConstructor
        @AllArgsConstructor
        public static class Schedule implements Serializable{
            @Serial
            private static final long serialVersionUID = 1L;
            /** 当日景点 ID 列表 */
            private List<String> attractionIds;
            /** 与景点一一对应的游玩提示 */
            private List<String> tips;
        }
    }

}
