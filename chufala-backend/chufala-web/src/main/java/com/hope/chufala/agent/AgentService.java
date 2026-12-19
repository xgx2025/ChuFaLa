package com.hope.chufala.agent;

import com.hope.chufala.agent.node.*;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.infra.task.RedisPlanTaskStore.Checkpoint;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IPlanHistoryService;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.StateGraph;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

/** 按节点保存候选和行程快照，重启时从第一个未完成的节点继续。 */
@Slf4j
@Service
public class AgentService implements TravelPlanningEngine {
    @Autowired
    private FetchCandidatesNode fetchCandidatesNode;
    @Autowired
    private PlanItineraryNode planItineraryNode;
    @Autowired
    private RecommendHotelNode recommendHotelNode;
    @Autowired
    private WeatherInquiryNode weatherInquiryNode;
    @Autowired
    private DistanceCalculationNode distanceCalculationNode;
    @Autowired
    private CalculateBudgetNode calculateBudgetNode;
    @Autowired
    private RedisPlanTaskStore planTaskStore;
    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;
    @Autowired
    private IPlanHistoryService planHistoryService;

    @Resource(name = "planNodeExecutor")
    private ThreadPoolTaskExecutor executor;

    private record Step(String name, NodeAction<TravelPlanState> action) {}

    @Override
    @Async("planExecutor")
    public void planTravel(String taskId, Long userId) {
        long started = System.currentTimeMillis();
        AgentTask task = planTaskStore.getTask(taskId);
        if (task == null || !userId.equals(task.getUserId()) || !planTaskStore.startTask(taskId)) return;
        boolean saving = false;
        try {
            var saved = planTaskStore.restore(taskId);
            var plan = task.getUserPlan();
            plan.validate();
            if (saved != null) {
                var history = planHistoryService.findByTaskId(taskId, userId);
                if (history != null) {
                    saving = true;
                    complete(taskId, history);
                    return;
                }
            }
            var result = runGraph(taskId, plan, saved);
            saving = true;
            var committed = planHistoryService.addHistory(taskId, userId, LocalDateTime.now(), plan,
                    result.masterPlan(), result.itinerarySkeleton());
            complete(taskId, committed);
            log.info("规划完成 taskId={}, elapsedMs={}, restored={}", taskId, System.currentTimeMillis() - started, saved != null);
        } catch (Exception ex) {
            Throwable cause = ex;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            log.warn("规划中断 taskId={}, reason={}, saving={}", taskId, cause.getClass().getSimpleName(), saving);
            if (saving || cause instanceof TransientDataAccessException) {
                planTaskStore.defer(taskId);
                return;
            }
            String message = cause instanceof PlanConstraintException ? cause.getMessage() : "规划失败或依赖超时，请稍后重试";
            if (planTaskStore.failTask(taskId, message)) planProgressStreamManager.failTask(taskId, message);
        }
    }

    private void complete(String id, TravelItineraryVO itinerary) {
        if (planTaskStore.completeTask(id, itinerary)) planProgressStreamManager.completeTask(id, itinerary);
    }

    private TravelPlanState runGraph(String taskId, UserPlanDTO plan, Checkpoint saved) throws Exception {
        var steps = List.of(new Step("fetchCandidate", fetchCandidatesNode),
                new Step("recommendAttraction", planItineraryNode), new Step("weatherInQuery", weatherInquiryNode),
                new Step("distanceCalculate", distanceCalculationNode), new Step("recommendHotel", recommendHotelNode),
                new Step("calculateBudget", calculateBudgetNode));
        var initial = new HashMap<String, Object>();
        initial.put(TravelPlanState.TASK_ID, taskId);
        initial.put(TravelPlanState.USER_PLAN, plan);
        if (saved != null) {
            initial.put(TravelPlanState.MASTER_PLAN, saved.summary());
            initial.put(TravelPlanState.CANDIDATE_ATTRACTIONS, saved.attractions());
            initial.put(TravelPlanState.CANDIDATE_HOTELS, saved.hotels());
            initial.put(TravelPlanState.ITINERARY_SKELETON, saved.itinerary());
            if (saved.next() == steps.size()) return new TravelPlanState(initial);
        }
        var graph = new StateGraph<TravelPlanState>(TravelPlanState.SCHEMA, TravelPlanState::new);
        String previous = StateGraph.START;
        for (int i = saved == null ? 0 : saved.next(); i < steps.size(); i++) {
            Step step = steps.get(i);
            int next = i + 1;
            graph.addNode(step.name(), state -> {
                long start = System.currentTimeMillis();
                return CompletableFuture.supplyAsync(() -> {
                    try {
                        return step.action().apply(state);
                    } catch (Exception ex) {
                        throw new CompletionException(ex);
                    }
                }, executor).orTimeout(75, TimeUnit.SECONDS).thenApply(output -> {
                    var merged = new HashMap<>(state.data());
                    merged.putAll(output);
                    var snapshot = new TravelPlanState(merged);
                    planTaskStore.checkpoint(taskId, new Checkpoint(next, snapshot.masterPlan(),
                            snapshot.candidateAttractions(), snapshot.candidateHotels(), snapshot.itinerarySkeleton()),
                            next == steps.size());
                    log.info("规划节点完成 taskId={}, node={}, elapsedMs={}, queued={}", taskId, step.name(),
                            System.currentTimeMillis() - start, executor.getQueueSize());
                    return output;
                });
            });
            graph.addEdge(previous, step.name());
            previous = step.name();
        }
        return graph.addEdge(previous, StateGraph.END).compile().invoke(initial).orElseThrow();
    }
}
