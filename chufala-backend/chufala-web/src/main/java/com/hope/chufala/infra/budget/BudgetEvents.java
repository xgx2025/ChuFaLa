package com.hope.chufala.infra.budget;

import com.hope.chufala.model.dto.budget.InteractivePlan.PlanEvent;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 只在读取一批事件时进入事务。客户端离开只停止追尾，不向工作流发取消。 */
@Component
@ConditionalOnProperty(name = "ai.budget.admission-enabled", havingValue = "true")
@RequiredArgsConstructor
public class BudgetEvents {
    private final PlanQueries queries;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(4);

    @PreDestroy void shutdown() { timer.shutdownNow(); }

    public SseEmitter open(long user, String task, String cursor) {
        // 首批在响应头提交前检查权限。异步回调只使用这个已认证的身份。
        var first = queries.replay(user, task, cursor);
        var out = new SseEmitter(90_000L);
        var closed = new AtomicBoolean();
        out.onCompletion(() -> closed.set(true));
        out.onError(error -> closed.set(true));
        out.onTimeout(() -> closed.set(true));
        class Subscription implements Runnable {
            private String last;
            private long sent = System.nanoTime();

            @Override public void run() {
                if (closed.get()) return;
                try {
                    List<PlanEvent> batch = last == null ? first : queries.replay(user, task, last);
                    for (var item : batch) {
                        if (closed.get()) return;
                        var view = item.data();
                        if (view.eventSeq().equals(last)) continue;
                        out.send(SseEmitter.event().id(view.eventSeq()).name(item.event())
                                .data(RunLedger.json(view).getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON));
                        last = view.eventSeq();
                        sent = System.nanoTime();
                    }
                    switch (batch.get(batch.size() - 1).data().status()) {
                        case QUEUED, RUNNING, SAVING -> {
                            if (System.nanoTime() - sent >= TimeUnit.SECONDS.toNanos(8)) {
                                out.send(SseEmitter.event().comment("keep-alive"));
                                sent = System.nanoTime();
                            }
                            if (!closed.get()) timer.schedule(this, 500, TimeUnit.MILLISECONDS);
                        }
                        default -> out.complete();
                    }
                } catch (IOException | RuntimeException disconnected) {
                    // 已提交的流不能再写 JSON 错误体，后续由浏览器凭游标恢复。
                    if (!closed.getAndSet(true)) out.complete();
                }
            }
        }
        new Subscription().run();
        return out;
    }
}
