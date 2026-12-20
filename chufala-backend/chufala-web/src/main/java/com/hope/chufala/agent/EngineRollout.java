package com.hope.chufala.agent;

import java.util.HashSet;
import java.util.Set;

/** 仅在创建任务或回复时分组。沿用聊天的分桶算法，重启及扩大比例时不重排。 */
public final class EngineRollout {
    private final int percent;
    private final Set<Long> users;

    public EngineRollout(String engine, int percent, String allowedUsers, String token) {
        if (!Set.of("java", "python").contains(engine) || percent < 0 || percent > 100) {
            throw new IllegalArgumentException("引擎必须为 java 或 python，比例必须为 0 到 100");
        }
        this.percent = "python".equals(engine) ? percent : 0;
        if (this.percent > 0 && !token.matches("[!-~]+")) throw new IllegalArgumentException("缺少内部凭证");
        var ids = new HashSet<Long>();
        if (!allowedUsers.isEmpty()) {
            for (String item : allowedUsers.split(",", -1)) {
                try {
                    long id = Long.parseLong(item.strip());
                    if (id <= 0) throw new NumberFormatException();
                    ids.add(id);
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("试用账号应为逗号分隔的正整数");
                }
            }
        }
        users = Set.copyOf(ids);
    }

    public boolean python(long userId) {
        return Math.floorMod(Long.hashCode(userId), 100) < percent
                && (users.isEmpty() || users.contains(userId));
    }

    @Override
    public String toString() {
        return "percent=" + percent + ", allowed=" + (users.isEmpty() ? "all" : users.size());
    }
}
