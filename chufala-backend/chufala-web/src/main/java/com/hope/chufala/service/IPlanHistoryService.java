package com.hope.chufala.service;

import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.model.vo.TravelItineraryVO;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 行程规划历史服务。
 *
 * @author 谢光湘
 */
public interface IPlanHistoryService {
    TravelItineraryVO findByTaskId(String taskId, Long userId);

    /**
     * 保存一条行程规划历史。
     *
     * @param userId      用户 ID
     * @param createTime  创建时间
     * @param userPlan    本次规划入参
     * @param planContent 规划内容摘要
     * @param planHistory 完整行程结果
     */
    TravelItineraryVO addHistory(String taskId, Long userId, LocalDateTime createTime, UserPlanDTO userPlan,
                                 String planContent, TravelItineraryVO planHistory);
    /**
     * 查询用户的规划历史列表。
     *
     * @param userId 用户 ID
     * @return 历史列表
     */
    List<PlanHistory> queryHistory(Long userId);

    /**
     * 查询指定 ID 的规划结果（校验归属）。
     *
     * @param id     历史记录 ID
     * @param userId 用户 ID
     * @return 完整行程结果
     */
    TravelItineraryVO queryPlanResult(Long id, Long userId);

    /** 只读比较已保存的版本，归属条件与当前行程相同。 */
    TravelItineraryVO queryVersion(Long id, Long userId, int version);

    /**
     * 读取指定行程的路线、住宿和费用，供关联追问使用（校验归属）。
     *
     * @param id     历史记录 ID
     * @param userId 用户 ID
     * @return 规划内容摘要
     */
    default String getPlanContentById(Long id, Long userId) {
        return getPlanContentById(id, userId, "");
    }

    String getPlanContentById(Long id, Long userId, String question);
}
