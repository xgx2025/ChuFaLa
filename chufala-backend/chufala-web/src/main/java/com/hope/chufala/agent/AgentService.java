package com.hope.chufala.agent;

import com.hope.chufala.agent.node.*;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.service.IPlanHistoryService;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

/** 按节点保存候选和行程快照，重启时从第一个未完成的节点继续。 */
@Slf4j
@Service
public class AgentService implements TravelPlanningEngine {
    @Autowired
    private RedisPlanTaskStore planTaskStore;
    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;
    @Autowired
    private IPlanHistoryService planHistoryService;

    @Resource(name = "planNodeExecutor")
    private ThreadPoolTaskExecutor executor;

    @Autowired
    private PythonPlanClient python;
    private final Map<PlanExecution, Future<?>> inFlight = new ConcurrentHashMap<>();

    @Override
    public void stop(AgentTask task) {
        if (!task.executable()) return;
        var future = inFlight.get(task.execution());
        if (future != null) future.cancel(true);
        python.stop(task.execution());
    }

    @Override
    @Async("planExecutor")
    public void planTravel(PlanExecution initial) {
        long started = System.currentTimeMillis();
        String id = initial.id();
        AgentTask task = planTaskStore.getTask(id);
        if (task == null || !task.executable() || !task.execution().equals(initial) || !planTaskStore.startTask(initial)) return;
        PlanExecution run = initial;
        AiEvents.record("attempt", "plan", id, run.attempt(), "step", run.step(),
                "ageMs", started - task.getCreatedAt());
        try {
            validateVersion(task);
            task.getUserPlan().validate();
            var state = task.isSaving() ? null : restore(task);
            while (!"Save".equals(run.step())) {
                long nodeStarted = System.currentTimeMillis();
                planTaskStore.begin(run);
                planProgressStreamManager.advanced(id);
                state = advance(task, run, state);
                planTaskStore.checkpoint(run, task, state);
                AiEvents.record("checkpoint", "plan", id, run.attempt(), "step", run.step(),
                        "elapsedMs", System.currentTimeMillis() - nodeStarted);
                log.info("规划节点完成 taskId={}, node={}, elapsedMs={}, queued={}, attempt={}, workflow={}",
                        id, run.step(), System.currentTimeMillis() - nodeStarted, executor.getQueueSize(),
                        run.attempt(), task.getWorkflowVersion());
                run = run.next();
                planProgressStreamManager.advanced(id);
            }
            // 首次提交与恢复提交都只使用 Redis 已封存的最终快照。
            task.setStep(run.step());
            if (!save(task, run)) return;
            AiEvents.record("terminal", "plan", id, run.attempt(), "status", "complete",
                    "elapsedMs", System.currentTimeMillis() - task.getCreatedAt());
            log.info("规划完成 taskId={}, elapsedMs={}, restored={}, totalMs={}, attempt={}", id,
                    System.currentTimeMillis() - started, run.attempt() > 1,
                    System.currentTimeMillis() - task.getCreatedAt(), run.attempt());
        } catch (Exception ex) {
            Throwable cause = ex;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            log.warn("规划中断 taskId={}, reason={}, attempt={}, node={}", id, cause.getClass().getSimpleName(),
                    run.attempt(), run.step());
            if ("Save".equals(run.step()) || ex instanceof DataAccessException || cause instanceof DataAccessException
                    || cause instanceof PythonPlanClient.Unavailable && !"FetchCandidates".equals(run.step())) {
                // 若最后一次写库仅丢失响应，先对账，不能再启动第三次接管。
                if ("Save".equals(run.step()) && run.attempt() == 3) {
                    try {
                        var saved = planHistoryService.findByTaskId(id, run.userId());
                        if (saved != null && planTaskStore.completeTask(run, saved)) {
                            AiEvents.record("terminal", "plan", id, run.attempt(), "status", "complete",
                                    "elapsedMs", System.currentTimeMillis() - task.getCreatedAt());
                            planProgressStreamManager.completeTask(id, saved);
                            return;
                        }
                    } catch (RuntimeException unavailable) {
                        log.warn("最终行程对账失败 taskId={}", id);
                    }
                }
                if (ex instanceof DataAccessException && !"Save".equals(run.step())) {
                    // Lua 可能已提交、仅响应丢失。仍限定原批次，不释放新执行器。
                    var latest = planTaskStore.getTask(id);
                    if (latest != null && latest.execution().equals(run.next())) run = run.next();
                }
                planTaskStore.defer(run);
                AiEvents.record("deferred", "plan", id, run.attempt(), "step", run.step(),
                        "reason", cause.getClass().getSimpleName());
                return;
            }
            String message = cause instanceof PlanConstraintException ? cause.getMessage()
                    : cause instanceof RejectedExecutionException ? "规划节点队列已满，请稍后重试"
                    : cause instanceof PythonPlanClient.Unavailable ? "规划服务暂不可用，请稍后重试"
                    : "规划失败或依赖超时，请稍后重试";
            if (planTaskStore.failTask(run, message)) {
                AiEvents.record("terminal", "plan", id, run.attempt(), "step", run.step(),
                        "status", cause instanceof PlanConstraintException ? "conflict" : "failed",
                        "reason", cause.getClass().getSimpleName(), "elapsedMs", System.currentTimeMillis() - task.getCreatedAt());
                planProgressStreamManager.failTask(id, message);
            }
        }
    }

    private void validateVersion(AgentTask task) {
        if (task.isSaving() != "Save".equals(task.getStep())) {
            throw new PlanConstraintException("规划版本不兼容，请重新提交");
        }
    }

    private boolean save(AgentTask task, PlanExecution run) {
        var result = planHistoryService.findByTaskId(run.id(), run.userId());
        if (result == null) {
            var frozen = planTaskStore.frozen(run, task);
            result = planHistoryService.addHistory(run.id(), run.userId(), LocalDateTime.now(),
                    task.getUserPlan(), frozen.summary(), frozen.itinerary());
        }
        if (!planTaskStore.completeTask(run, result)) return false;
        planProgressStreamManager.completeTask(run.id(), result);
        return true;
    }

    private TravelPlanState restore(AgentTask task) {
        var initial = new HashMap<String, Object>();
        initial.put("workflowVersion", task.getWorkflowVersion());
        initial.put(TravelPlanState.TASK_ID, task.getTaskId());
        initial.put(TravelPlanState.USER_PLAN, task.getUserPlan());
        var saved = planTaskStore.restore(task);
        if (saved != null) {
            if (saved.outlook() != null) initial.put("outlook", saved.outlook());
            initial.put(TravelPlanState.MASTER_PLAN, saved.summary());
            initial.put(TravelPlanState.CANDIDATE_ATTRACTIONS, saved.attractions());
            initial.put(TravelPlanState.CANDIDATE_HOTELS, saved.hotels());
            if (saved.itinerary() != null) initial.put(TravelPlanState.ITINERARY_SKELETON, saved.itinerary());
        }
        return new TravelPlanState(initial);
    }

    private TravelPlanState advance(AgentTask task, PlanExecution run, TravelPlanState state) throws Exception {
        long deadline = Math.min(task.getCreatedAt() + 300_000, System.currentTimeMillis() + 75_000);
        var job = new FutureTask<Map<String, Object>>(() -> {
            planTaskStore.checkRunning(run);
            return python.advance(run, state, deadline);
        });
        inFlight.put(run, job);
        try {
            executor.execute(job);
            var merged = new HashMap<>(state.data());
            merged.putAll(job.get(Math.max(0, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS));
            return new TravelPlanState(merged);
        } finally {
            inFlight.remove(run, job);
            if (!job.isDone()) {
                job.cancel(true);
                python.stop(run);
            }
        }
    }
}
