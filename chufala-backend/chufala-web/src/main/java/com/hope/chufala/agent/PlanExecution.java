package com.hope.chufala.agent;

/** 入队时绑定批次，异步回调始终携带原步骤，不能重新读取并冒用接管者身份。 */
public record PlanExecution(String id, Long userId, int attempt, String step) {
    public PlanExecution next() {
        return new PlanExecution(id, userId, attempt, PlanStep.valueOf(step).next().name());
    }
}
