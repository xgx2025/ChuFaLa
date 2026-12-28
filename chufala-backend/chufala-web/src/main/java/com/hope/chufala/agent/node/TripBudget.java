package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.vo.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

final class TripBudget {
    private TripBudget() {}

    static BudgetSummaryVO calculate(TravelPlanState state, TravelBudget response) {
        return calculate(state, response, true);
    }

    /** 按当前首选住宿核价，不改变传入的行程和候选。 */
    static BudgetSummaryVO estimate(TravelPlanState state, TravelBudget response) {
        return calculate(state, response, false);
    }

    private static BudgetSummaryVO calculate(TravelPlanState state, TravelBudget response, boolean adjustHotels) {
        var plan = state.userPlan();
        var days = state.itinerarySkeleton().getDailySchedules();
        var missing = new ArrayList<String>();
        BigDecimal tickets = BigDecimal.ZERO;
        var nights = days.stream().filter(d -> plan.needsRoom(d.getDay())).toList();
        BigDecimal rooms = BigDecimal.valueOf(plan.getRoomCount());
        for (var day : days) {
            for (var activity : day.getActivities()) {
                if (known(activity.getPrice())) {
                    tickets = tickets.add(money(activity.getPrice()).multiply(BigDecimal.valueOf(plan.getPeople())));
                } else missing.add("第" + day.getDay() + "天门票 " + activity.getName());
            }
        }
        int pricedNights = 0;
        BigDecimal stays = BigDecimal.ZERO;
        for (var day : nights) {
            var hotels = day.getRecommendHotels();
            if (hotels == null || hotels.isEmpty() || !known(hotels.get(0).getPrice())) {
                missing.add("第" + day.getDay() + "晚房价");
            } else {
                pricedNights++;
                stays = stays.add(money(hotels.get(0).getPrice()).multiply(rooms));
            }
        }
        var amounts = new LinkedHashMap<String, BigDecimal>();
        amounts.put("门票费用", tickets);
        if (nights.isEmpty() || pricedNights > 0) amounts.put("住宿费用", stays);
        if (response != null && response.budgetList != null) {
            for (var item : response.budgetList) {
                if (item == null || !known(item.amount)) continue;
                if ("交通费用".equals(item.category) || "餐饮费用".equals(item.category)) {
                    amounts.putIfAbsent(item.category, money(item.amount));
                }
            }
        }
        for (String category : List.of("交通费用", "餐饮费用")) {
            if (!amounts.containsKey(category)) missing.add(category);
        }
        BigDecimal total = amounts.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal limit = money(plan.getBudget());
        var summary = new BudgetSummaryVO();
        // 超预算时仅重选一次住宿，保留全部景点，不重复调用模型。
        if (adjustHotels && total.compareTo(limit) > 0) {
            var cheapest = state.candidateHotels().stream().filter(h -> known(h.getPrice()))
                    .min(Comparator.comparing(HotelInfoVO::getPrice));
            if (cheapest.isPresent()) {
                var cheap = cheapest.get();
                for (var day : nights) {
                    var hotels = day.getRecommendHotels();
                    if (hotels == null || hotels.isEmpty() || !known(hotels.get(0).getPrice())) continue;
                    var savings = money(hotels.get(0).getPrice()).subtract(money(cheap.getPrice())).multiply(rooms);
                    if (savings.signum() <= 0) continue;
                    total = total.subtract(savings);
                    amounts.put("住宿费用", amounts.get("住宿费用").subtract(savings));
                    day.setRecommendHotels(List.of(cheap));
                    summary.setHotelAdjusted(true);
                    if (total.compareTo(limit) <= 0) break;
                }
            }
        }
        var items = new ArrayList<BudgetItemVO>();
        for (var entry : amounts.entrySet()) {
            BigDecimal amount = entry.getValue();
            if ("门票费用".equals(entry.getKey()) && amount.signum() == 0
                    && missing.stream().anyMatch(m -> m.contains("天门票"))) continue;
            double ratio = total.signum() == 0 ? 0 : amount.divide(total, 6, RoundingMode.HALF_UP).doubleValue();
            items.add(new BudgetItemVO(entry.getKey(), amount.doubleValue(), ratio));
        }
        summary.setRoomNights(nights.size() * plan.getRoomCount());
        summary.setTotal(total.doubleValue());
        summary.setBreakdown(items);
        summary.setMissing(missing);
        var difference = total.subtract(limit).max(BigDecimal.ZERO);
        summary.setOverBudget(difference);
        summary.setEstimateNote("已知费用估算 ¥" + total + "，含" + summary.getRoomNights() + "间夜，预订以实时报价为准"
                + (summary.isHotelAdjusted() ? "，已优先改选低价住宿" : "")
                + (missing.isEmpty() ? "" : "，未计入 " + String.join("、", missing))
                + (difference.signum() > 0 ? "，超出 ¥" + difference
                        + (adjustHotels ? "，可提高预算或缩短住宿" : "") : ""));
        return summary;
    }

    private static boolean known(Double price) {
        return price != null && Double.isFinite(price) && price >= 0;
    }

    private static BigDecimal money(double amount) {
        return BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP);
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class TravelBudget{
        /** 分项预算列表（交通、餐饮） */
        private List<Budget> budgetList;

        /** 单个预算分项 */
        @Data
        @NoArgsConstructor
        @AllArgsConstructor
        static class Budget{
            /** 费用类别 */
            private String category;
            /** 金额（元） */
            private Double amount;
        }
    }

}
