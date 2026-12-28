package com.hope.chufala.model.dto.budget;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.hope.chufala.model.dto.TripConstraints;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

/** 仅用于试点协议。独立解码，不改变 Spring 或旧规划客户端的 Jackson 配置。 */
public final class BudgetContract {
    private BudgetContract() {}

    public static JsonMapper mapper() {
        return JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .withCoercionConfig(LogicalType.Textual, config -> {
                    for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                            CoercionInputShape.Boolean)) config.setCoercion(shape, CoercionAction.Fail);
                }).build();
    }

    static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("预算协议字段不匹配");
    }

    static void uuid(String value) {
        require(value != null && value.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"));
    }

    static void id(String value) {
        require(value != null && value.matches("[0-9]{1,19}"));
    }

    static void instant(String value) {
        require(value != null && value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z"));
        OffsetDateTime.parse(value);
    }

    static void workflow(String value) {
        require("budget-lg-v1".equals(value));
    }

    static void text(String value) {
        require(value != null && !value.isBlank());
    }

    static void money(long value) {
        require(value >= 0 && value <= 9_007_199_254_740_991L);
    }

    public enum Direction { lodging, tickets }
    public enum WaitReason { over_budget, missing, no_savings, limit, price_changed }
    public enum Step { FetchCandidates, PlanItinerary, WeatherInquiry, DistanceCalculation, RecommendHotel, Budget }

    /** 表单允许省略部分约束。只在此处处理缺省值，保持确认字段的严格布尔校验。 */
    @JsonDeserialize(builder = Rules.Builder.class)
    public record Rules(String pace, String group, String transport, Double maxWalkKm,
                        List<String> mustVisit, List<String> avoid, boolean continuousStay) {
        public static final class Builder {
            @JsonSetter(nulls = Nulls.FAIL) public String pace;
            @JsonSetter(nulls = Nulls.FAIL) public String group;
            @JsonSetter(nulls = Nulls.FAIL) public String transport;
            @JsonSetter(nulls = Nulls.FAIL) public List<String> mustVisit;
            @JsonSetter(nulls = Nulls.FAIL) public List<String> avoid;
            public Double maxWalkKm;
            public boolean continuousStay;

            public Rules build() {
                return new Rules(pace, group, transport, maxWalkKm, mustVisit, avoid, continuousStay);
            }
        }

        public Rules {
            var rules = new TripConstraints(pace, group, transport, maxWalkKm, mustVisit, avoid, continuousStay);
            pace = rules.pace();
            group = rules.group();
            transport = rules.transport();
            mustVisit = rules.mustVisit();
            avoid = rules.avoid();
        }
    }

    public record Change(Direction direction, int day, String before, String after, long savingsCents) {
        public Change {
            id(before);
            id(after);
            money(savingsCents);
            require(direction != null && day >= 1 && day <= 14 && !before.equals(after) && savingsCents > 0);
        }
    }

    /** 仅汇总已知费用。缺价时不能以零元视作免费。 */
    public record Estimate(String currency, String scope, long limitCents, long totalCents, long overBudgetCents,
                           long ticketsCents, long lodgingCents, long transportCents, long mealsCents,
                           int roomNights, List<String> missing, List<String> excluded, String estimatedAt,
                           String basis) {
        public Estimate {
            require("CNY".equals(currency) && "GROUP_TOTAL".equals(scope));
            money(limitCents);
            money(totalCents);
            money(ticketsCents);
            money(lodgingCents);
            money(transportCents);
            money(mealsCents);
            require(limitCents <= 9_999_999_900L && roomNights >= 0 && roomNights <= 390);
            require(totalCents == ticketsCents + lodgingCents + transportCents + mealsCents
                    && overBudgetCents == Math.max(0, totalCents - limitCents));
            missing = List.copyOf(missing);
            excluded = List.copyOf(excluded);
            require(!excluded.isEmpty());
            missing.forEach(BudgetContract::text);
            excluded.forEach(BudgetContract::text);
            instant(estimatedAt);
            text(basis);
        }

        boolean needsAcceptance() {
            return overBudgetCents > 0 || !missing.isEmpty();
        }
    }

    public enum RefreshSource { nightly_room, attractions, hotels, estimates, weather }

    public record RefreshDiff(int previousDraftVersion, long previousTotalCents, List<RefreshSource> sources) {
        public RefreshDiff {
            money(previousTotalCents);
            sources = List.copyOf(sources);
            require(previousDraftVersion > 0 && !sources.isEmpty() && sources.stream().distinct().count() == sources.size());
        }
    }

    static void checkWait(WaitReason reason, Estimate estimate, int revisions, List<Change> changes,
                          int version, RefreshDiff refresh) {
        require(reason != null && estimate != null);
        if (refresh != null) require(refresh.previousDraftVersion == version - 1
                && refresh.previousDraftVersion > revisions);
        if (!estimate.needsAcceptance()) {
            require(refresh != null && reason == WaitReason.price_changed
                    && changes.size() == 1 && changes.get(0) == null);
            return;
        }
        if (reason == WaitReason.over_budget) {
            require(estimate.overBudgetCents > 0 && revisions < 2 && !changes.isEmpty() && changes.size() <= 2
                    && changes.stream().allMatch(c -> c != null && c.savingsCents <= estimate.totalCents)
                    && changes.stream().map(Change::direction).distinct().count() == changes.size());
        } else {
            WaitReason expected = estimate.overBudgetCents == 0 ? WaitReason.missing
                    : revisions == 2 ? WaitReason.limit : WaitReason.no_savings;
            require(reason == expected && changes.size() == 1 && Objects.isNull(changes.get(0)));
        }
    }
}
