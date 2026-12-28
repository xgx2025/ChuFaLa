package com.hope.chufala.infra.budget;

import com.hope.chufala.model.dto.budget.InteractivePlan.Capabilities;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/** 新建名单不影响已受理任务。未部署准入守卫时不开放新路径。 */
@Component
@RequiredArgsConstructor
public class BudgetPolicy {
    private final Environment env;
    private final BudgetGraphClient graph;

    boolean resume() {
        return env.getProperty("ai.budget.admission-enabled", Boolean.class, false)
                && env.getProperty("ai.budget.graph-resume-enabled", Boolean.class, false);
    }

    private boolean eligible(long user) {
        return switch (env.getProperty("ai.budget.graph-rollout", "off")) {
            case "allowlist" -> Arrays.stream(env.getProperty("ai.budget.graph-users", "").split(","))
                    .anyMatch(v -> v.strip().equals(Long.toString(user)));
            case "percent" -> {
                int n = env.getProperty("ai.budget.graph-percent", Integer.class, 0);
                yield n > 0 && n <= 100 && Math.floorMod(Long.hashCode(user), 100) < n;
            }
            default -> false;
        };
    }

    public Capabilities capabilities(long user) {
        boolean ready = resume() && graph.binding() != null;
        return new Capabilities(ready && eligible(user), ready, "CNY", "GROUP_TOTAL", 9_999_999_900L, 2,
                "AUTO_IF_COMPLETE_WITHIN_LIMIT_EXCEPT_REFRESH");
    }
}
