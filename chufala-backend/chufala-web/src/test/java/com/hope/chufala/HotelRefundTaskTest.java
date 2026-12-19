package com.hope.chufala;

import com.alipay.api.AlipayApiException;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.hope.chufala.infra.payment.AlipayTemplate;
import com.hope.chufala.mapper.HotelRefundMapper;
import com.hope.chufala.model.entity.PayRecord;
import com.hope.chufala.task.HotelRefundTask;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.Mockito.*;

class HotelRefundTaskTest {
    @Test
    void uncertainRefundRequiresMatchingQueryAndSameRequestId() throws Exception {
        var mapper = mock(HotelRefundMapper.class);
        var channel = mock(AlipayTemplate.class);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        var task = new HotelRefundTask(mapper, channel, new TransactionTemplate(tx));
        var payment = new PayRecord();
        payment.setId(1L);
        payment.setOrderId(100L);
        payment.setMoney(new BigDecimal("12.50"));
        payment.setTradeNo("trade");
        when(mapper.due()).thenReturn(List.of(payment));
        when(mapper.claim(1L)).thenReturn(1, 1, 0);
        when(mapper.markRefunded(payment)).thenReturn(1);
        doThrow(new AlipayApiException("timeout")).when(channel).refundSandbox(100L, "trade", "hotel-100", payment.getMoney());
        var proof = new AlipayTradeFastpayRefundQueryResponse();
        proof.setCode("10000");
        proof.setOutTradeNo("100");
        proof.setTradeNo("trade");
        proof.setOutRequestNo("hotel-100");
        proof.setRefundStatus("REFUND_SUCCESS");
        proof.setRefundAmount("12.49");
        when(channel.querySandboxRefund(100L, "hotel-100")).thenReturn(proof);
        task.reconcile();
        verify(mapper).recordOutcome(100L, "hotel-100", "MISMATCH");
        verify(mapper, never()).markRefunded(any());
        proof.setRefundAmount("12.50");
        task.reconcile();
        task.reconcile();
        verify(channel, times(2)).refundSandbox(100L, "trade", "hotel-100", payment.getMoney());
        verify(mapper).markRefunded(payment);
        verify(mapper).recordOutcome(100L, "hotel-100", "CONFIRMED");
    }
}
