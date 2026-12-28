package com.hope.chufala.model.dto.budget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.model.dto.budget.BudgetContract.Change;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;

/** 与 Python budget/identity.py 一致的图报文摘要。仅对已按 DTO 补齐默认值的请求计算。 */
public final class BudgetIdentity {
    private static final JsonMapper JSON = BudgetContract.mapper();

    private BudgetIdentity() {}

    public static StepRequest step(Operation op, long deadline, Plan plan, State state) {
        var request = new StepRequest(op, deadline, plan, state);
        return new StepRequest(bind(op, request), deadline, plan, state);
    }

    public static StartRequest start(Operation op, long deadline, GraphRef graph, BudgetInput snapshot) {
        var request = new StartRequest(op, deadline, graph, snapshot);
        return new StartRequest(bind(op, request), deadline, graph, snapshot);
    }

    public static ResumeRequest resume(Operation op, long deadline, GraphRef graph, Command command) {
        var request = new ResumeRequest(op, deadline, graph, command);
        return new ResumeRequest(bind(op, request), deadline, graph, command);
    }

    private static Operation bind(Operation op, Object request) {
        ObjectNode input = JSON.valueToTree(request);
        input.remove("deadlineEpochMs");
        ((ObjectNode) input.required("operation")).remove(Arrays.asList("inputDigest", "epoch", "operationId"));
        return new Operation(op.taskId(), op.workflowVersion(), op.schemaVersion(), op.graphRevision(),
                op.epoch(), op.operationId(), op.stepId(), digest(input));
    }

    public static String evidence(BudgetInput snapshot) {
        ObjectNode data = JSON.valueToTree(snapshot);
        data.set("roomPrices", rooms(snapshot));
        return digest(data);
    }

    public static ArrayNode rooms(BudgetInput snapshot) {
        ArrayNode prices = JSON.createArrayNode();
        snapshot.roomPrices().stream().sorted(Comparator.comparing(RoomPrice::hotelId).thenComparing(RoomPrice::date))
                .forEach(price -> {
                    ObjectNode item = JSON.valueToTree(price);
                    item.remove("sampledAt");
                    prices.add(item);
                });
        return prices;
    }

    public static String preview(Operation op, GraphRef graph, String draftDigest, Change change) {
        ObjectNode binding = JSON.createObjectNode();
        ObjectNode operation = JSON.valueToTree(op);
        operation.remove("epoch");
        binding.set("operation", operation);
        binding.set("graph", JSON.valueToTree(graph));
        return digest(JSON.createArrayNode().add(binding).add(draftDigest).add(JSON.<JsonNode>valueToTree(change)));
    }

    static String digest(JsonNode data) {
        StringBuilder json = new StringBuilder();
        append(data, json);
        try {
            byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void append(JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            var keys = new ArrayList<String>();
            node.fieldNames().forEachRemaining(keys::add);
            keys.sort((a, b) -> Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),
                    b.getBytes(StandardCharsets.UTF_8)));
            out.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) out.append(',');
                String key = keys.get(i);
                quote(key, out);
                append(node.get(key), out.append(':'));
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) out.append(',');
                append(node.get(i), out);
            }
            out.append(']');
        } else if (node.isFloatingPointNumber()) {
            out.append(decimal(node.doubleValue()));
        } else if (node.isTextual()) {
            quote(node.textValue(), out);
        } else if (node.isIntegralNumber() || node.isBoolean() || node.isNull()) {
            out.append(node.asText());
        } else {
            throw new IllegalArgumentException("不支持的预算报文类型");
        }
    }

    // Python repr 使用可往返的最短十进制。兼容 JDK 17 和 21 的不同 Double.toString 实现。
    private static String decimal(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("非有限数");
        if (value == 0) return Double.toString(value);
        BigDecimal exact = new BigDecimal(value);
        BigDecimal number = exact;
        boolean powerOfTwo = Math.scalb(Math.abs(value), -Math.getExponent(value)) == 1;
        for (int precision = 1; precision <= 17; precision++) {
            number = exact.round(new MathContext(precision, RoundingMode.HALF_EVEN));
            if (number.doubleValue() == value) break;
            // 二的幂两侧的相邻浮点数间距不同，另一侧也可能存在可往返短值。
            if (powerOfTwo) {
                number = exact.round(new MathContext(precision, RoundingMode.UP));
                if (number.doubleValue() == value) break;
            }
        }
        number = number.stripTrailingZeros();
        int exponent = number.precision() - number.scale() - 1;
        if (exponent >= -4 && exponent < 16) {
            return number.toPlainString() + (number.scale() <= 0 ? ".0" : "");
        }
        int power = Math.abs(exponent);
        return number.movePointLeft(exponent).stripTrailingZeros().toPlainString()
                + (exponent < 0 ? "e-" : "e+") + (power < 10 ? "0" : "") + power;
    }

    private static void quote(String s, StringBuilder out) {
        out.append('"');
        s.codePoints().forEach(c -> {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 32) out.append("\\u00").append(HexFormat.of().toHexDigits((byte) c));
                    else if (c >= 0xd800 && c <= 0xdfff) throw new IllegalArgumentException("无效的 Unicode");
                    else out.appendCodePoint(c);
                }
            }
        });
        out.append('"');
    }
}
