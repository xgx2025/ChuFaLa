package com.hope.chufala.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.model.vo.ChatProgress.Detail;
import com.hope.chufala.model.vo.ChatProgress.Kind;
import com.hope.chufala.model.vo.TripProposal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 从已完成的查询中提取可展示的短标签。禁止直接发布参数、工具原文和业务卡片。 */
final class ChatStepDetails {
    private static final Pattern LABEL = Pattern.compile(
            "[\\p{L}\\p{N} ·《》()（）【】、，。&‘’“”'\\-—～~+°℃]{1,80}");
    private static final Pattern CITY = Pattern.compile("[\\p{IsHan}·]{2,24}");
    private static final Pattern TEMPERATURE = Pattern.compile("-?\\d{1,2}(\\.\\d)?");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private ChatStepDetails() {}

    static Detail tool(Kind kind, JsonNode args, JsonNode result) {
        String city = args.path("city").asText("");
        if (!CITY.matcher(city).matches()) city = null;
        return switch (kind) {
            case ATTRACTIONS, HOTELS -> names(city, result);
            case ROOMS -> {
                if (result.has("rooms")) yield names(label(result.path("name")), result.path("rooms"));
                var available = result.path("availableRooms");
                if (available.isInt() && available.intValue() >= 0) {
                    yield new Detail(null, List.of("查询时可订 " + available.intValue() + " 间"));
                }
                yield names(null, result);
            }
            case WEATHER -> forecasts(city, result);
            case CLOCK -> clock(result);
            // 订单、报价、账号等敏感操作只展示动作、状态和耗时。
            default -> null;
        };
    }

    static Detail knowledge(JsonNode hit) {
        String place = label(hit.path("attraction"));
        String topic = label(hit.path("topic"));
        String source = label(hit.path("source"));
        if (place == null || topic == null || source == null || place.length() + topic.length() > 80) return null;
        return new Detail(place + topic, List.of(source));
    }

    static Detail proposal(TripProposal.Diff diff) {
        var names = diff.after().stops().stream().map(TripProposal.Stop::name)
                .filter(ChatStepDetails::safe).distinct().limit(50).toList();
        return names.isEmpty() ? null : new Detail("第 " + diff.day() + " 天", names);
    }

    private static boolean safe(String value) {
        return value != null && !value.isBlank() && LABEL.matcher(value).matches();
    }

    private static String label(JsonNode node) {
        return safe(node.textValue()) ? node.textValue().strip() : null;
    }

    private static Detail names(String subject, JsonNode rows) {
        var items = new LinkedHashSet<String>();
        if (rows.isArray()) {
            for (var row : rows) {
                String name = label(row.path("name"));
                if (name != null) items.add(name);
                if (items.size() == 50) break;
            }
        } else {
            String name = label(rows.path("name"));
            if (name != null) items.add(name);
        }
        return items.isEmpty() ? null : new Detail(subject, List.copyOf(items));
    }

    private static Detail forecasts(String city, JsonNode rows) {
        var items = new LinkedHashSet<String>();
        for (var row : rows) {
            String text = label(row.path("daytime"));
            if (text == null || text.length() > 32) continue;
            try {
                var date = LocalDate.parse(row.path("date").asText());
                String low = row.path("low").asText();
                String high = row.path("high").asText();
                String range = TEMPERATURE.matcher(low).matches() && TEMPERATURE.matcher(high).matches()
                        ? " " + low + "～" + high + "℃" : "";
                items.add(date.getMonthValue() + "月" + date.getDayOfMonth() + "日 " + text + range);
                if (items.size() == 7) break;
            } catch (DateTimeException ignored) {
                // 缺少可靠日期时不展示该条预报。
            }
        }
        return items.isEmpty() ? null : new Detail(city, List.copyOf(items));
    }

    private static Detail clock(JsonNode value) {
        try {
            return new Detail(null, List.of(LocalDateTime.parse(value.asText()).format(CLOCK)));
        } catch (DateTimeException ignored) {
            return null;
        }
    }
}
