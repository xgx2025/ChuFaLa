package com.hope.chufala.task;

import com.hope.chufala.agent.TravelPlanningEngine;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.RejectedExecutionException;

/** 独立于 SSE 订阅回收已失联的规划任务。 */
@Component
@RequiredArgsConstructor
public class PlanRecoveryTask {
    private final RedisPlanTaskStore tasks;
    private final TravelPlanningEngine agent;

    @Scheduled(fixedDelay = 10000)
    public void recover() {
        for (String id : tasks.dueTasks()) {
            if (!tasks.reclaim(id)) continue;
            var task = tasks.getTask(id);
            if (task == null) continue;
            try {
                agent.planTravel(task.execution());
            } catch (RejectedExecutionException ex) {
                if (task.isSaving()) tasks.defer(task.execution());
                else tasks.failTask(task.execution(), "恢复队列已满，请重新提交");
            }
        }
    }
}
