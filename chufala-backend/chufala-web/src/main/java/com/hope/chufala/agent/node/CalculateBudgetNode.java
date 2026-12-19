package com.hope.chufala.agent.node;

import com.hope.chufala.agent.ModelPolicy;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.vo.*;
import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import lombok.NoArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 门票按人计费，住宿按首选酒店的间夜估价计费。 */
@Slf4j
@Component
public class CalculateBudgetNode implements NodeAction<TravelPlanState> {
    @Resource(name = ModelPolicy.STRUCTURED_PLANNING)
    private ChatClient chatClient;
    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;

    /**
     * 计算行程预算并写回行程骨架。
     *
     * <p>交通和餐饮按分类名称识别；模型漏掉任一分类时保留已有费用，不因列表长度中断规划。
     *
     * @param state 规划状态（需含 masterPlan 与 itinerarySkeleton）
     * @return 含更新后 itinerarySkeleton 的状态增量
     * @throws Exception 节点执行异常
     */
    @Override
    public Map<String, Object> apply(TravelPlanState state) throws Exception {
        log.info("===CalculateBudgetNode节点===");
        log.info("开始计算旅游预算");
        planProgressStreamManager.stageStarted(state.taskId(), "budget", "正在核算门票、住宿、交通和餐饮费用");
        //大模型预算餐饮、交通费用
        String userPrompt =
            """
            这是行程计划：%s，人数：%s,游玩天数：%s。预算一下交通费用和餐饮费用。
            请填充category字段（分类选择为“交通费用”、“餐饮费用”）和amount字段（分类的费用）。
            请严格按照纯json格式返回。
            """
            .formatted(state.masterPlan(), state.userPlan().getPeople(), state.userPlan().getDayNum());
        var call = chatClient.prompt()
                .system("你是一位旅游预算师。")
                .user(userPrompt)
                .call();
        var response = PlanModelUsage.read(call, TravelBudget.class, state.taskId());
        var itinerary = state.itinerarySkeleton();
        var summary = calculate(state, response);
        itinerary.setBudgetSummary(summary);
        planProgressStreamManager.stageCompleted(state.taskId(), "budget", "行程预算已汇总", summary.getEstimateNote());
        return Map.of(TravelPlanState.ITINERARY_SKELETON, itinerary);
    }

    static BudgetSummaryVO calculate(TravelPlanState state, TravelBudget response) {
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
        if (total.compareTo(limit) > 0) {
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
                + (difference.signum() > 0 ? "，超出 ¥" + difference + "，可提高预算或缩短住宿" : ""));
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
