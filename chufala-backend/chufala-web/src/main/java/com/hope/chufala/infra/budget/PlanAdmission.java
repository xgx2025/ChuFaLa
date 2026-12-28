package com.hope.chufala.infra.budget;

import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.RejectedExecutionException;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;

/** 所有实例就绪后才能统一开启。准入守卫本身不开放新路由，也不负责派发。 */
@Service
@ConditionalOnProperty(name = "ai.budget.admission-enabled", havingValue = "true")
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NEVER)
public class PlanAdmission {
    private final PlanRunMapper db;
    private final PlanCommands commands;
    private final RedisPlanTaskStore redis;

    public Created create(long user, CreatePlan request, String preferenceRevision) {
        principal(user);
        try {
            var prior = commands.prior(user, request, preferenceRevision);
            if (prior != null) return prior;
            // 在事务外读 Redis。若读前后有普通任务预留（即使已经释放），旧读数也不得用于建单。
            var gate = db.gate(user);
            check(gate == null || gate.pendingTaskId() == null, unavailable);
            check(!redis.hasActivePlan(user), active_task);
            return commands.create(user, request, preferenceRevision, gate == null ? 0 : gate.revision());
        } catch (DataAccessException | IllegalStateException failure) {
            throw new PlanConflict(unavailable);
        }
    }

    public String ordinary(long user, UserPlanDTO form) {
        String task = id();
        try {
            commands.reserve(user, task);
            try {
                redis.submitReserved(user, form, task);
            } catch (RedisPlanTaskStore.AlreadyActive known) {
                commands.release(user, task);
                throw known;
            }
            // 结果不明或进程中断时保留预留号，禁止按 TTL 自行放行。
            commands.release(user, task);
            return task;
        } catch (PlanConflict | DataAccessException | IllegalStateException failure) {
            if (failure instanceof PlanConflict c && c.reason == active_task)
                throw new RedisPlanTaskStore.AlreadyActive();
            throw new RejectedExecutionException("暂时无法确认规划占用", failure);
        }
    }
}
