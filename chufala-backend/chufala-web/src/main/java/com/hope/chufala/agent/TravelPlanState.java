package com.hope.chufala.agent;

import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 一次执行的业务快照，Redis 仅序列化显式的 Checkpoint 字段。 */
public final class TravelPlanState {
    private final Map<String, Object> data;

    public TravelPlanState(Map<String, Object> snapshot) {
        data = java.util.Collections.unmodifiableMap(new HashMap<>(snapshot));
    }

    public Map<String, Object> data() { return data; }

    @SuppressWarnings("unchecked")
    private <T> java.util.Optional<T> value(String key) {
        return java.util.Optional.ofNullable((T) data.get(key));
    }

    public record Forecast(String date, String dayweather, String daytemp, String nighttemp) {}
    public record Outlook(String queriedAt, List<Forecast> forecasts, String source, List<String> attributions) {
        public Outlook {
            // 迁移前的 Redis 检查点没有保存来源。
            if (source == null) source = "高德地图 MCP";
            if (attributions == null) attributions = List.of();
        }
    }

    public Outlook outlook() { return this.<Outlook>value("outlook").orElse(null); }
    public String workflow() { return this.<String>value("workflowVersion").orElseThrow(); }

    /** 任务 ID */
    public static final String TASK_ID = "taskId";

    /** 用户规划入参 */
    public static final String USER_PLAN = "userPlan";

    /** 行程摘要 */
    public static final String MASTER_PLAN = "masterPlan";

    /** 候选景点列表 */
    public static final String CANDIDATE_ATTRACTIONS = "candidateAttractions";
    /** 候选酒店列表 */
    public static final String CANDIDATE_HOTELS = "candidateHotels";

    /** 逐步填充的行程骨架 */
    public static final String ITINERARY_SKELETON = "itinerarySkeleton";

    /**
     * 读取任务 ID。
     *
     * @return 任务 ID，缺失时返回空串
     */
    public String taskId(){return this.<String>value(TASK_ID).orElse("");}

    /**
     * 读取用户规划入参。
     *
     * @return 规划入参，缺失时返回空对象
     */
    public UserPlanDTO userPlan(){
        return this.<UserPlanDTO>value(USER_PLAN).orElse(new UserPlanDTO());
    }
    /**
     * 读取行程摘要。
     *
     * @return 总计划文本，缺失时返回空串
     */
    public String masterPlan(){return this.<String>value(MASTER_PLAN).orElse("");}
    /**
     * 读取候选景点列表。
     *
     * @return 可修改的候选景点列表
     */
    public List<AttractionInfoVO> candidateAttractions() {

        return this.<List<AttractionInfoVO>>value(CANDIDATE_ATTRACTIONS)
                .map(ArrayList::new)
                .orElse(new ArrayList<>());
    }
    /**
     * 读取候选酒店列表。
     *
     * @return 候选酒店列表，缺失时返回空列表
     */
    public List<HotelInfoVO> candidateHotels(){
        return this.<List<HotelInfoVO>>value(CANDIDATE_HOTELS).orElse(List.of());
    }

    /**
     * 读取行程骨架。
     *
     * @return 行程骨架，缺失时返回 null
     */
    public TravelItineraryVO itinerarySkeleton(){
        return this.<TravelItineraryVO>value(ITINERARY_SKELETON).orElse(null);
    }
}
