package com.hope.chufala.infra.budget;

import com.hope.chufala.mapper.PlanRunMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.*;

/** 独立于 Redis 规划扫描。进程内队列满时保留数据库中的原任务，下一轮继续认领。 */
@Component
@ConditionalOnProperty(name = "ai.budget.admission-enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class BudgetScheduler {
    private final PlanRunMapper db;
    private final PlanRunScanner scanner;
    private final BudgetGraphClient graph;
    private final BudgetRunner runner;
    private final PlanSaving saving;
    private final BudgetPolicy policy;
    private final String worker = RunLedger.id();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    @PostConstruct void start() {
        timer.scheduleWithFixedDelay(this::tick, 0, 300, TimeUnit.MILLISECONDS);
    }

    @PreDestroy void close() {
        timer.shutdownNow();
        pool.shutdownNow();
    }

    void tick() {
        try {
            scanner.expirePage(64);
            for (var seal : db.saving(32)) submit(seal.taskId(), () -> save(seal));
            if (!policy.resume() || busy.size() >= 4) return;
            var keys = scanner.runnable(32);
            if (keys.isEmpty()) return;
            String binding = graph.binding();
            for (var key : keys) {
                if (binding != null) submit(key.taskId(), () -> runner.run(key, worker, binding));
                else scanner.timeout(key);
            }
        } catch (RuntimeException failure) {
            log.warn("budget scan failure={}", failure.getClass().getSimpleName());
        }
    }

    private void save(PlanRunMapper.Seal seal) {
        try {
            saving.save(seal);
        } catch (org.springframework.dao.DuplicateKeyException conflict) {
            saving.quarantine(seal);
            throw conflict;
        } catch (DataAccessException | org.springframework.transaction.TransactionException unknown) {
            // 下次扫描重新加锁查历史。若已提交，完成事件与历史一起可见。
            throw unknown;
        } catch (RuntimeException invalid) {
            saving.quarantine(seal);
            throw invalid;
        }
    }

    private void submit(String task, Runnable job) {
        if (busy.size() >= 4 || !busy.add(task)) return;
        try {
            pool.execute(() -> {
                try {
                    job.run();
                } catch (RuntimeException failure) {
                    log.warn("budget task={} failure={}", task.substring(0, 8), failure.getClass().getSimpleName());
                } finally {
                    busy.remove(task);
                }
            });
        } catch (RejectedExecutionException full) {
            busy.remove(task);
        }
    }
}
