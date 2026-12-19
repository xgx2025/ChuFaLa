package com.hope.chufala.agent.node;

/** 可直接向用户解释的规划约束冲突。 */
public class PlanConstraintException extends IllegalStateException {
    public PlanConstraintException(String message) {
        super(message + "，请调整日期、天数或偏好后重试");
    }
}
