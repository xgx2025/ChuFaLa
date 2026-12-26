package com.hope.chufala.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

/** 仅记录执行编号、受控枚举和数值，禁止传入正文、凭证或工具参数。 */
@Slf4j
public final class AiEvents {
    private static final ObjectMapper JSON = new ObjectMapper();

    private AiEvents() {}

    public static void record(String event, String flow, String id, int attempt, Object... metrics) {
        try {
            var row = new LinkedHashMap<String, Object>();
            row.put("eventId", UUID.randomUUID().toString());
            row.put("event", event);
            row.put("flow", flow);
            row.put("operation", id);
            row.put("attempt", attempt);
            row.put("timestampMs", System.currentTimeMillis());
            for (int i = 0; i < metrics.length; i += 2) {
                row.put((String) metrics[i], metrics[i + 1]);
            }
            log.info("m7_event {}", JSON.writeValueAsString(row));
        } catch (Exception ignored) {
            // 日志写入失败不能改变业务结果。
        }
    }
}
