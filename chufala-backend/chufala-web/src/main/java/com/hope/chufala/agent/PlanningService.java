package com.hope.chufala.agent;

import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.infra.budget.PlanAdmission;
import org.springframework.beans.factory.annotation.Autowired;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IPlanHistoryService;
import java.util.concurrent.RejectedExecutionException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 统一处理规划的创建、归属校验、取消与订阅。 */
@Service
@RequiredArgsConstructor
public class PlanningService {
    private final TravelPlanningEngine engine;
    private final RedisPlanTaskStore tasks;
    private final PlanProgressStreamManager progress;
    private final IPlanHistoryService history;
    @Autowired(required = false)
    private PlanAdmission admission;

    public String submit(Long userId, UserPlanDTO request) {
        request.validate();
        String id = admission == null ? tasks.submitTask(userId, request) : admission.ordinary(userId, request);
        AiEvents.record("accepted", "plan", id, 1, "route", "python-v2");
        try {
            engine.planTravel(new PlanExecution(id, userId, 1, PlanStep.FetchCandidates.name()));
            return id;
        } catch (RejectedExecutionException ex) {
            AiEvents.record("terminal", "plan", id, 1, "status", "failed", "stage", "queue");
            tasks.removeTask(id);
            throw ex;
        }
    }

    public String cancel(Long userId, String id) {
        if (tasks.cancel(id, userId)) {
            var cancelled = tasks.getTask(id);
            AiEvents.record("terminal", "plan", id, cancelled == null ? 0 : cancelled.getAttempt(),
                    "status", "cancelled");
            if (cancelled != null) engine.stop(cancelled);
            progress.advanced(id);
            return null;
        }
        var task = requireTask(userId, id);
        return (task.getStatus() == TaskStatus.PROCESSING || task.getStatus() == TaskStatus.PENDING) ? "SAVING" : task.getStatus().name();
    }

    public TravelItineraryVO find(Long userId, String id) {
        var result = history.findByTaskId(id, userId);
        if (result == null) requireTask(userId, id);
        return result;
    }

    public SseEmitter subscribe(Long userId, String id, String cursor) {
        requireTask(userId, id);
        var emitter = new SseEmitter(300_000L);
        progress.subscribe(id, emitter, cursor);
        return emitter;
    }

    private AgentTask requireTask(Long userId, String id) {
        var task = tasks.getTask(id);
        if (task == null || !userId.equals(task.getUserId())) {
            throw new ResourceNotFoundException("任务不存在");
        }
        return task;
    }
}
