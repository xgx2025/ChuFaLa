package com.hope.chufala.agent.node;

import com.hope.chufala.common.util.Gcj02DistanceCalculator;
import com.hope.chufala.model.dto.TripConstraints;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.model.vo.TravelItineraryVO.Range;

import java.util.*;
import java.util.regex.Pattern;

/** Python 只决定顺序与候选。按本地快照独立校验和投影时间，提案也走同一规则。 */
public final class TripTiming {
    private TripTiming() {}

    private static final Pattern DURATION = Pattern.compile("建议(?:游玩|游览|停留)\\s*[:：]?\\s*(\\d{1,3})\\s*(分钟|小时)");

    static int duration(AttractionInfoVO stop) {
        if (stop.getVisit() != null && "手动设置".equals(stop.getVisit().source())) return stop.getVisit().minutes();
        return suggestedMinutes(stop).orElse(60);
    }

    private static OptionalInt suggestedMinutes(AttractionInfoVO stop) {
        var match = DURATION.matcher(Objects.toString(stop.getDescription(), ""));
        if (match.find()) {
            int minutes = Integer.parseInt(match.group(1)) * ("小时".equals(match.group(2)) ? 60 : 1);
            if (minutes > 0 && minutes <= 720) return OptionalInt.of(minutes);
        }
        return OptionalInt.empty();
    }

    public static String setting(AttractionInfoVO stop) {
        var tags = Objects.toString(stop.getTags(), "");
        String text = tags + " " + stop.getName();
        boolean inside = text.matches(".*(室内|文化场馆|博物馆|美术馆|展馆|科技馆).*");
        boolean outside = text.matches(".*(室外|自然景观|自然风光|户外|江河湖泊|步道|公园|茶园|古街|瀑布|峡谷|植物园).*");
        if (inside == outside) return "unknown";
        return inside ? "indoor" : "outdoor";
    }

    static String clock(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    public static int start(AttractionInfoVO stop) {
        return java.time.LocalTime.parse(stop.getVisit().start()).toSecondOfDay() / 60;
    }

    static int slot(AttractionInfoVO stop, int arrival) {
        String hours = stop.getOpenTime();
        ItineraryAssembler.nextSlot(hours, arrival);
        int length = duration(stop);
        if ((hours.contains("全天") || hours.contains("24小时")) && arrival + length <= 1440) return arrival;
        var match = ItineraryAssembler.HOURS.matcher(hours);
        int best = Integer.MAX_VALUE;
        while (match.find()) {
            int from = Integer.parseInt(match.group(1)) * 60 + Integer.parseInt(match.group(2));
            int end = Integer.parseInt(match.group(3)) * 60 + Integer.parseInt(match.group(4));
            int visit = Math.max(from, arrival);
            if (visit + length <= end && end <= 1440) best = Math.min(best, visit);
        }
        if (best == Integer.MAX_VALUE) throw new PlanConstraintException(stop.getName() + " 无法在闭馆前游览完，请更换日期或景点");
        return best;
    }

    public static void project(List<AttractionInfoVO> stops, TripConstraints rules, Map<String, Integer> fixed) {
        int arrival = 540;
        double walked = 0;
        for (int i = 0; i < stops.size(); i++) {
            var stop = stops.get(i);
            if (rules.avoid().contains(stop.getName())) throw new PlanConstraintException("路线包含避开项");
            int visit = slot(stop, Math.max(arrival, fixed.getOrDefault(stop.getId(), 0)));
            if (fixed.getOrDefault(stop.getId(), visit) != visit)
                throw new PlanConstraintException("调整会推迟锁定时段，请决定是否允许更改时间");
            int length = duration(stop);
            Integer travel = null;
            int rest = 0;
            stop.setDrivingTime(null);
            stop.setDistance(null);
            if (i + 1 < stops.size()) {
                rest = rules.restMinutes();
                var next = stops.get(i+1);
                if (stop.getPosition() == null || next.getPosition() == null) {
                    if (rules.maxWalkKm() != null) throw new PlanConstraintException("缺少坐标，无法核对步行上限");
                    stop.setDistance("暂无坐标，暂留30分钟，待核实");
                    travel = 30;
                } else {
                    double km = Gcj02DistanceCalculator.calculateDistance(stop.getPosition(), next.getPosition());
                    walked += km;
                    if (!Double.isFinite(km) || rules.maxWalkKm() != null && walked > rules.maxWalkKm())
                        throw new PlanConstraintException("无法满足步行上限，请换站或调整出行方式");
                    travel = Math.max(1, (int) Math.ceil(km * 60 / rules.speed()));
                    stop.setDistance(String.format(Locale.ROOT, "%.2fkm（直线估算）", km));
                    stop.setDrivingTime(rules.transport() + "约" + travel + "分钟");
                }
            }
            String source = stop.getVisit() != null && "手动设置".equals(stop.getVisit().source())
                    ? "手动设置" : suggestedMinutes(stop).isEmpty() ? "默认估算" : "景点介绍建议";
            stop.setVisit(new AttractionInfoVO.Visit(clock(visit), clock(visit + length), length,
                    source, setting(stop), travel, rest));
            arrival = visit + length + (travel == null ? 0 : travel) + rest;
        }
    }

    static List<Range> ranges(UserPlanDTO plan) {
        int units = plan.getPeople() * plan.getDayNum();
        boolean metro = Set.of("北京","上海","广州","深圳","杭州").contains(plan.getDestination());
        int travel = switch (plan.rules().transport()) {
            case "步行" -> 0;
            case "驾车" -> metro ? 50 : 40;
            default -> metro ? 15 : 10;
        };
        int meals = metro ? 80 : 60;
        String basis = "本地经验规则 v1 · " + plan.getDestination() + " · " + plan.getPeople() + "人 × " + plan.getDayNum() + "天";
        return List.of(new Range("交通费用", travel * units, travel * units * 2, basis + " · " + plan.rules().transport()),
                new Range("餐饮费用", meals * units, meals * units * 2, basis));
    }

    static Map<String, Long> estimates(UserPlanDTO plan) {
        var amounts = new LinkedHashMap<String,Long>();
        for (var range : ranges(plan)) amounts.put(range.category(), (range.low() + range.high()) * 50L);
        return amounts;
    }

    public static void describe(TravelItineraryVO trip) {
        var info = trip.getPlanning();
        var rules = info.constraints();
        var notes = new ArrayList<String>();
        notes.add("09:00 起排，站间按直线距离和" + rules.transport() + " " + rules.speed() + " km/h 估算，另留"
                + rules.restMinutes() + "分钟休息。开放时段以景点资料为准，节假日、实际路况和园内步行待核实");
        notes.add("室内外根据景点名称和标签推断。交通和餐饮取区间中值。住宿按入住区间房型估算，逐晚库存缺失时参考基础库存，预订前需重新报价");
        for (var day : trip.getDailySchedules()) {
            String label = "第" + day.getDay() + "天";
            if (day.getTemperature() == null) notes.add(label + "暂无预报，出发前请核实");
            if (day.getActivities().stream().anyMatch(a -> a.getPosition() == null))
                notes.add(label + "缺少坐标，相关路程待核实，站间暂留30分钟");
            if (day.getRecommendHotels() != null && day.getRecommendHotels().stream()
                    .anyMatch(h -> h.getLatitude() == null || h.getLongitude() == null))
                notes.add(label + "酒店位置待核实");
        }
        trip.setPlanning(new TravelItineraryVO.PlanningInfo(info.workflow(), info.model(), info.prompt(),
                info.preferences(), rules, info.repairs(), notes, info.ranges()));
    }
}
