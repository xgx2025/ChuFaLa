package com.hope.chufala.agent;

/** 任务创建与恢复共用的规划入口。 */
public interface TravelPlanningEngine {
    void planTravel(String taskId, Long userId);
}
