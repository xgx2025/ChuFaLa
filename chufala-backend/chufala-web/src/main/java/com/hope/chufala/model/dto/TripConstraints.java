package com.hope.chufala.model.dto;

import java.io.Serializable;
import java.util.List;

/** 必去、避开和步行上限为硬条件，其余为排序偏好。 */
public record TripConstraints(String pace, String group, String transport, Double maxWalkKm,
                              List<String> mustVisit, List<String> avoid, boolean continuousStay)
        implements Serializable {
    public static final TripConstraints DEFAULT = new TripConstraints(null, null, null, null, null, null, false);

    public TripConstraints {
        pace = pace == null ? "标准" : pace;
        group = group == null ? "普通" : group;
        transport = transport == null ? "公交" : transport;
        mustVisit = names(mustVisit);
        avoid = names(avoid);
        if (!List.of("标准", "轻松", "紧凑").contains(pace) || !List.of("普通", "亲子", "长者").contains(group)
                || !List.of("公交", "步行", "驾车").contains(transport)) throw new IllegalArgumentException("请核对节奏、人群和交通方式");
        if (maxWalkKm != null && (!"步行".equals(transport) || !Double.isFinite(maxWalkKm)
                || maxWalkKm <= 0 || maxWalkKm > 100)) throw new IllegalArgumentException("选择步行后请填写每天站间步行上限（0–100 公里）");
        if (mustVisit.stream().anyMatch(avoid::contains)) throw new IllegalArgumentException("请确认同一景点是必去还是避开");
    }

    private static List<String> names(List<String> items) {
        if (items == null) return List.of();
        if (items.size() > 12 || items.stream().anyMatch(s -> s == null || s.isBlank() || s.length() > 50))
            throw new IllegalArgumentException("请填写最多 12 个景点全名");
        return items.stream().map(String::strip).distinct().toList();
    }

    public int restMinutes() {
        return !"普通".equals(group) || "轻松".equals(pace) ? 20 : "紧凑".equals(pace) ? 5 : 10;
    }

    public int speed() {
        return "步行".equals(transport) ? 4 : "驾车".equals(transport) ? 20 : 10;
    }
}
