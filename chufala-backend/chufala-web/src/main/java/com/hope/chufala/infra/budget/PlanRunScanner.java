package com.hope.chufala.infra.budget;

import com.hope.chufala.mapper.PlanRunMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 分页取得候选，每笔单独加锁复查。 */
@Service
@lombok.extern.slf4j.Slf4j
@RequiredArgsConstructor
public class PlanRunScanner {
    private final PlanRunMapper db;
    private final PlanQueries queries;
    private final PlanWorkers workers;

    void timeout(PlanRunMapper.Key key) { workers.timeout(key); }

    public long expirePage(int size) {
        long expired = 0;
        for (var key : db.expired(db.now(), page(size))) {
            try {
                if (queries.expire(key)) expired++;
            } catch (RuntimeException failure) {
                log.warn("budget expiry task={} failure={}", key.taskId().substring(0, 8),
                        failure.getClass().getSimpleName());
            }
        }
        return expired;
    }

    public List<PlanRunMapper.Key> runnable(int size) {
        return db.queue(db.now(), page(size));
    }

    private int page(int size) {
        if (size < 1 || size > 512) throw new IllegalArgumentException("扫描页大小超限");
        return size;
    }
}
