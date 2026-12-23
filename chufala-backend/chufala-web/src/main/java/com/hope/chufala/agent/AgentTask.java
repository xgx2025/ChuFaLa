package com.hope.chufala.agent;

import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 行程规划任务。
 *
 * <p>提交后由 RedisPlanTaskStore 存入 Redis，供异步执行与进度订阅时按 taskId 检索。
 *
 * @author 谢光湘
 */
@Data
@NoArgsConstructor
public class AgentTask {
    /**
     * 任务ID
     */
    private String taskId;
    /** 提交任务的用户 ID，仅用于服务端归属校验。 */
    private Long userId;
    /**
     * 用户旅游的相关信息
     */
    private UserPlanDTO  userPlan;
    /**
     * 任务状态
     */
    private TaskStatus status;
    /**
     * 行程规划结果
     */
    private TravelItineraryVO result;
    private String engine = "python";
    private String workflowVersion = "python-v2";
    private int schemaVersion = 1;
    private int attempt = 1;
    private String step = "FetchCandidates";
    private long createdAt = System.currentTimeMillis();
    private boolean saving;

    public boolean executable() {
        return "python".equals(engine) && "python-v2".equals(workflowVersion) && schemaVersion == 1;
    }

    public PlanExecution execution() {
        return new PlanExecution(taskId, userId, attempt, step);
    }

    /**
     * 构造不含结果的初始任务（提交时使用）。
     *
     * @param taskId   任务 ID
     * @param userId   提交用户 ID
     * @param userPlan 规划入参
     * @param status   初始状态
     */
    public AgentTask(String taskId, Long userId, UserPlanDTO userPlan, TaskStatus status) {
        this.taskId = taskId;
        this.userId = userId;
        this.userPlan = userPlan;
        this.status = status;
    }
}
