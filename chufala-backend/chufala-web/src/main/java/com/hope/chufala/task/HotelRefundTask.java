package com.hope.chufala.task;

import com.hope.chufala.infra.payment.AlipayTemplate;
import com.hope.chufala.mapper.HotelRefundMapper;
import com.hope.chufala.model.entity.PayRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;

/** 仅限沙箱。渠道返回不确定时保留待退款状态，最多认领五轮，之后需人工核查。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "alipay.sandbox-refunds", havingValue = "true")
public class HotelRefundTask {
    private final HotelRefundMapper refunds;
    private final AlipayTemplate channel;
    private final TransactionTemplate transaction;

    @Scheduled(fixedDelay = 60000)
    public void reconcile() {
        for (PayRecord payment : refunds.due()) {
            if (refunds.claim(payment.getId()) != 1) continue;
            String requestId = "hotel-" + payment.getOrderId();
            String outcome;
            try {
                outcome = process(payment, requestId);
            } catch (Exception ex) {
                log.warn("沙箱退款结果待确认 orderId={}, reason={}", payment.getOrderId(), ex.getClass().getSimpleName());
                outcome = "UNKNOWN";
            }
            String result = outcome;
            transaction.executeWithoutResult(status -> {
                if ("CONFIRMED".equals(result) && refunds.markRefunded(payment) != 1) {
                    throw new IllegalStateException("支付流水已变化");
                }
                refunds.recordOutcome(payment.getOrderId(), requestId, result);
            });
        }
    }

    private String process(PayRecord payment, String requestId) throws Exception {
        if (payment.getTradeNo() == null || payment.getTradeNo().isBlank() || payment.getMoney().signum() <= 0) {
            return "INVALID_PAYMENT";
        }
        Long orderId = payment.getOrderId();
        // 发起请求的同步响应不推进状态。响应丢失也通过同一退款单号查证。
        try {
            channel.refundSandbox(orderId, payment.getTradeNo(), requestId, payment.getMoney());
        } catch (com.alipay.api.AlipayApiException ignored) {
            log.warn("沙箱退款提交结果未知，转查单 orderId={}", orderId);
        }
        var response = channel.querySandboxRefund(orderId, requestId);
        if (response == null || !response.isSuccess() || !"REFUND_SUCCESS".equals(response.getRefundStatus())) {
            return "UNCONFIRMED";
        }
        if (!requestId.equals(response.getOutRequestNo()) || !orderId.toString().equals(response.getOutTradeNo())
                || !payment.getTradeNo().equals(response.getTradeNo())
                || payment.getMoney().compareTo(new BigDecimal(response.getRefundAmount())) != 0) {
            return "MISMATCH";
        }
        return "CONFIRMED";
    }
}
