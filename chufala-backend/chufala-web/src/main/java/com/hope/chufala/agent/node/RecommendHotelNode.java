package com.hope.chufala.agent.node;

import com.hope.chufala.agent.ModelPolicy;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import lombok.NoArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 酒店推荐节点。
 *
 * <p>由 DeepSeek 模型按行程与候选酒店为每天挑选若干酒店（每天 3 个左右、不超过 5 个），
 * 本地再按酒店 ID 补全信息，写入对应日程的 recommendHotels。
 *
 * @author 谢光湘
 */
@Slf4j
@Component
public class RecommendHotelNode implements NodeAction<TravelPlanState>{
    @Resource(name = ModelPolicy.STRUCTURED_PLANNING)
    private ChatClient chatClient;
    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;


    /**
     * 为每日行程推荐酒店并写回行程骨架。
     *
     * @param state 规划状态（需含 itinerarySkeleton 与候选酒店）
     * @return 含更新后 itinerarySkeleton 的状态增量
     * @throws Exception 节点执行异常
     */
    @Override
    public Map<String, Object> apply(TravelPlanState state) throws Exception {
        log.info("===RecommendHotelNode节点===");
        log.info("开始推荐酒店");
        planProgressStreamManager.stageStarted(state.taskId(), "stays", "正在匹配每日住宿");
        UserPlanDTO userPlan = state.userPlan();
        //查询酒店列表
        TravelItineraryVO itinerary = state.itinerarySkeleton();
        List<DailyScheduleVO> dailyScheduleList = itinerary.getDailySchedules();
        var nights = dailyScheduleList.stream().filter(d -> userPlan.needsRoom(d.getDay())).toList();
        var candidates = new LinkedHashMap<String, HotelInfoVO>();
        for (var h : state.candidateHotels()) candidates.put(h.getId().toString(), h);
        if (!nights.isEmpty() && !candidates.isEmpty()) {
            var options = candidates.values().stream().map(h -> "%s|%s|%s|%s".formatted(
                    h.getId(), h.getName(), h.getPrice(), h.getRating())).toList();
            String prompt = """
                    按行程%s，为第%s天的每一晚选择1至5家酒店，首选排第一。
                    每晚只返回候选ids和选择理由reasons。候选（ID|名称|每间估价|评分）%s。
                    需要%d间，总旅行预算%s元，偏好%s。
                    """.formatted(state.masterPlan(), nights.stream().map(DailyScheduleVO::getDay).toList(),
                    options, userPlan.getRoomCount(), userPlan.getBudget(), userPlan.getPreferences());
            var call = chatClient.prompt().system("根据用户行程和要求推荐酒店").user(prompt).call();
            var response = PlanModelUsage.read(call, HotelList.class, state.taskId());
            if (response == null || response.getDailyHotels() == null || response.getDailyHotels().size() != nights.size()) {
                throw new PlanConstraintException("酒店推荐与入住晚数不符");
            }
            for (int i = 0; i < nights.size(); i++) {
                var selection = response.getDailyHotels().get(i);
                if (selection == null || selection.getIds() == null || selection.getIds().isEmpty()
                        || selection.getIds().size() > 5) throw new PlanConstraintException("酒店推荐数量无效");
                var hotels = new ArrayList<HotelInfoVO>();
                for (String id : selection.getIds()) {
                    var hotel = candidates.get(id);
                    if (hotel == null || hotels.contains(hotel)) {
                        throw new PlanConstraintException("酒店重复或不在本次候选内");
                    }
                    hotels.add(hotel);
                }
                nights.get(i).setRecommendHotels(hotels);
            }
        }
        if (nights.isEmpty()) {
            planProgressStreamManager.stageCompleted(state.taskId(), "stays", "无需住宿", "入住区间为零晚");
            return Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary);
        }
        long daysWithHotels = dailyScheduleList.stream()
                .filter(day -> day.getRecommendHotels() != null && !day.getRecommendHotels().isEmpty())
                .count();
        planProgressStreamManager.stageCompleted(state.taskId(), "stays",
                daysWithHotels > 0 ? "每日住宿已安排" : "酒店候选暂未匹配到",
                daysWithHotels > 0 ? "已为 " + daysWithHotels + " 天安排酒店候选" : "暂无可用的酒店候选");
        return Map.of(TravelPlanState.ITINERARY_SKELETON,itinerary);
    }


    /** 大模型返回的酒店推荐结果 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HotelList {
        /** 逐日推荐酒店 */
        private List<DailyHotel> dailyHotels;
    }

    /** 单日推荐酒店（候选 ID 和选择理由） */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class DailyHotel {
        /** 酒店 ID 列表 */
        private List<String> ids;
        /** 选择理由 */
        private List<String> reasons;
    }
}
