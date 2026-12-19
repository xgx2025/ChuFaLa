package com.hope.chufala.agent.node;

import com.hope.chufala.agent.ModelPolicy;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import jakarta.annotation.Resource;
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
import lombok.extern.slf4j.Slf4j;
import lombok.NoArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 行程骨架生成节点。
 *
 * <p>模型选择景点，服务端校验候选并生成摘要。
 *
 * @author 谢光湘
 */
@Slf4j
@Component
public class PlanItineraryNode implements NodeAction<TravelPlanState> {
    @Resource(name = ModelPolicy.STRUCTURED_PLANNING)
    private ChatClient chatClient;
    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;


    /**
     * 生成逐日行程骨架与总计划。
     *
     * @param state 规划状态（需含 userPlan 与候选景点）
     * @return 含 masterPlan 与 itinerarySkeleton 的状态增量；模型未返回日程时抛出异常
     */
    @Override
    public Map<String, Object> apply(TravelPlanState state) {
        log.info("===PlanItineraryNode节点===");
        log.info("开始规划行程");
        planProgressStreamManager.stageStarted(state.taskId(), "routes", "正在编排每日路线和景点");
        UserPlanDTO userPlan = state.userPlan();
        var candidates = new LinkedHashMap<String, AttractionInfoVO>();
        for (var a : state.candidateAttractions()) candidates.put(a.getId(), a);
        if (candidates.isEmpty()) throw new PlanConstraintException("目的地暂无开放景点");
        if (candidates.size() < userPlan.getDayNum()) throw new PlanConstraintException("开放景点不足以安排每日不重复的路线");
        var options = candidates.values().stream().map(a -> "%s|%s|%s|%s|%s|%s".formatted(
                a.getId(), a.getName(), a.getAddress(), a.getOpenTime(), a.getTags(), a.getPrice())).toList();
        String prompt = """
                为%s的%d人从%s起规划%d天，每天1至6个景点，全程不重复，按开放时间排序。
                仅返回每天的候选ID attractionIds 和一一对应的选择理由 tips。
                候选（ID|名称|地址|开放时间|标签|票价）%s。偏好%s，总预算%s元。
                """.formatted(userPlan.getDestination(), userPlan.getPeople(), userPlan.getStartDate(),
                userPlan.getDayNum(), options, userPlan.getPreferences(), userPlan.getBudget());
        var call = chatClient.prompt().system("你是一位旅游行程规划师。").user(prompt).call();
        var response = PlanModelUsage.read(call, PlanVo.class, state.taskId());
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
        planProgressStreamManager.stageCompleted(state.taskId(), "routes", "每日路线已编排",
                "已安排 " + days.size() + " 天的游览路线");
        return Map.of(TravelPlanState.MASTER_PLAN, summary.toString(), TravelPlanState.ITINERARY_SKELETON, itinerary);
    }

    private static final Pattern HOURS = Pattern.compile(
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
