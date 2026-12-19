package com.hope.chufala.agent;

import com.hope.chufala.infra.task.RedisPlanTaskStore.WeatherPreview;
import com.hope.chufala.model.vo.DailyScheduleVO;
import java.util.List;

/** 持久化和内部协议使用节点名。只有旧 Java 图可读取数字游标。 */
public enum PlanStep {
    FetchCandidates("candidates", "正在搜集目的地的景点和酒店"),
    PlanItinerary("routes", "正在编排每日路线和景点"),
    WeatherInquiry("logistics", "正在查询高德天气"),
    DistanceCalculation("logistics", "正在计算景点间距离和路程时间"),
    RecommendHotel("stays", "正在匹配每日住宿"),
    CalculateBudget("budget", "正在核算门票、住宿、交通和餐饮费用"),
    Save("", "");

    public final String stage;
    public final String message;

    PlanStep(String stage, String message) {
        this.stage = stage;
        this.message = message;
    }

    public PlanStep next() {
        return switch (this) {
            case FetchCandidates -> PlanItinerary;
            case PlanItinerary -> WeatherInquiry;
            case WeatherInquiry -> DistanceCalculation;
            case DistanceCalculation -> RecommendHotel;
            case RecommendHotel -> CalculateBudget;
            case CalculateBudget -> Save;
            case Save -> throw new IllegalStateException("已进入保存阶段");
        };
    }

    public static PlanStep legacy(int next) {
        return switch (next) {
            case 0 -> FetchCandidates;
            case 1 -> PlanItinerary;
            case 2 -> WeatherInquiry;
            case 3 -> DistanceCalculation;
            case 4 -> RecommendHotel;
            case 5 -> CalculateBudget;
            case 6 -> Save;
            default -> throw new IllegalArgumentException("未知旧版节点");
        };
    }

    public record Progress(String message, String summary, List<WeatherPreview> weather) {
        Progress(String message, String summary) { this(message, summary, null); }
    }

    public Progress progress(TravelPlanState state) {
        var trip = state.itinerarySkeleton();
        List<DailyScheduleVO> days = this == FetchCandidates ? List.of() : trip.getDailySchedules();
        return switch (this) {
            case FetchCandidates -> new Progress("目的地线索已备齐", "找到 " + state.candidateAttractions().size()
                    + " 个景点、" + state.candidateHotels().size() + " 家酒店候选");
            case PlanItinerary -> new Progress("每日路线已编排", "已安排 " + days.size() + " 天的游览路线");
            case WeatherInquiry -> {
                var preview = days.stream().filter(d -> d.getTemperature() != null)
                        .map(d -> new WeatherPreview(d.getDay(), d.getWeather(), d.getTemperature())).toList();
                yield new Progress("天气查询结束，正在计算景点间路程",
                        "高德地图 " + days.get(0).getWeatherQueriedAt() + "，查到 " + preview.size() + " 天预报", preview);
            }
            case DistanceCalculation -> {
                long count = days.stream().filter(d -> d.getTemperature() != null).count();
                yield new Progress("景点间路线已核对", count > 0
                        ? "已核对 " + count + " 天的天气，并完善 " + days.size() + " 天的景点间路线"
                        : "已完善 " + days.size() + " 天的景点间路线，天气信息暂缺");
            }
            case RecommendHotel -> {
                if (days.stream().noneMatch(d -> state.userPlan().needsRoom(d.getDay()))) {
                    yield new Progress("无需住宿", "入住区间为零晚");
                }
                long count = days.stream().filter(d -> d.getRecommendHotels() != null
                        && !d.getRecommendHotels().isEmpty()).count();
                yield count == 0 ? new Progress("酒店候选暂未匹配到", "暂无可用的酒店候选")
                        : new Progress("每日住宿已安排", "已为 " + count + " 天安排酒店候选");
            }
            case CalculateBudget -> new Progress("行程预算已汇总",
                    trip.getBudgetSummary().getEstimateNote());
            case Save -> throw new IllegalStateException("保存阶段不产生节点进度");
        };
    }
}
