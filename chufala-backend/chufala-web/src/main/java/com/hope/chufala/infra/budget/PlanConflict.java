package com.hope.chufala.infra.budget;

import com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason;

/** 稳定业务原因，后续由试点控制器映射到协议状态码。 */
public class PlanConflict extends RuntimeException {
    public final FailureReason reason;

    public PlanConflict(FailureReason reason) {
        super(reason.name());
        this.reason = reason;
    }

    /** 到期是已成功持久化的业务终态，向本人的本次请求返回 410。 */
    static final class Expired extends PlanConflict {
        Expired() { super(FailureReason.expired); }
    }
}
