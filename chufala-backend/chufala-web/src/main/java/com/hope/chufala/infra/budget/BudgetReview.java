package com.hope.chufala.infra.budget;

import com.hope.chufala.agent.node.TripTiming;
import com.hope.chufala.model.dto.TripConstraints;
import com.hope.chufala.model.dto.budget.BudgetContract.Change;
import com.hope.chufala.model.dto.budget.BudgetContract.RefreshSource;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetContract.Direction;
import com.hope.chufala.model.dto.budget.BudgetContract.Estimate;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.vo.AttractionInfoVO;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.hope.chufala.infra.budget.RunLedger.check;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.invalid_request;

/** 只在 Java 已核候选上投影一处差异。费用取逐晚采样与成人票，图不能改价或替换未选分支。 */
final class BudgetReview {
    private BudgetReview() {}

    private static void require(boolean valid) { check(valid, invalid_request); }

    private static Attraction attraction(State state, String id) {
        return state.attractions().stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseThrow(() -> new PlanConflict(invalid_request));
    }

    private static RoomPrice room(BudgetInput in, String hotel, int night) {
        String date = LocalDate.parse(in.plan().checkIn()).plusDays(night).toString();
        return in.roomPrices().stream().filter(p -> p.hotelId().equals(hotel) && p.date().equals(date)).findFirst()
                .orElseThrow(() -> new PlanConflict(invalid_request));
    }

    static void costs(BudgetInput in, Estimate e) {
        long tickets = 0, lodging = 0;
        var missing = new ArrayList<String>();
        var plan = in.plan();
        var s = in.state();
        var names = new HashSet<String>();
        for (int i = 0; i < s.routes().size(); i++) {
            for (String id : s.routes().get(i)) {
                var a = attraction(s, id);
                require(!plan.constraints().avoid().contains(a.name()));
                names.add(a.name());
                if (a.priceCents() == null) missing.add("第" + (i + 1) + "天门票 " + a.name());
                else tickets = Math.addExact(tickets, a.priceCents() * plan.people());
            }
        }
        require(names.containsAll(plan.constraints().mustVisit()));
        int first = firstNight(plan);
        for (int i = 0; i < s.stays().size(); i++) {
            var row = s.stays().get(i);
            Long price = row.isEmpty() ? null : room(in, row.get(0), i).priceCents();
            if (price == null) missing.add("第" + (i + first) + "晚房价");
            else lodging = Math.addExact(lodging, price * plan.roomCount());
        }
        for (String key : List.of("交通费用", "餐饮费用")) if (!s.estimates().containsKey(key)) missing.add(key);
        require(e.limitCents() == plan.budgetCents() && tickets == e.ticketsCents() && lodging == e.lodgingCents()
                && e.roomNights() == plan.roomCount() * s.stays().size()
                && e.transportCents() == s.estimates().getOrDefault("交通费用", 0L)
                && e.mealsCents() == s.estimates().getOrDefault("餐饮费用", 0L) && e.missing().equals(missing));
    }

    private static int firstNight(Plan p) {
        return 1 + (int) ChronoUnit.DAYS.between(LocalDate.parse(p.startDate()), LocalDate.parse(p.checkIn()));
    }

    // 仅投影已核对的改动，展示名和日期来自同一版快照，不暴露完整候选。
    static String describe(BudgetInput in, Change change) {
        var state = in.state();
        java.util.function.Function<String,String> name = id -> change.direction() == Direction.lodging
                ? state.hotels().stream().filter(h -> h.id().equals(id)).findFirst().orElseThrow().name()
                : attraction(state, id).name();
        var date = LocalDate.parse(in.plan().startDate()).plusDays(change.day() - 1L);
        return date + " · " + name.apply(change.before()) + " 换为 " + name.apply(change.after());
    }

    static BudgetInput apply(BudgetInput in, Change change) {
        if (change == null) return in;
        var s = in.state();
        var plan = in.plan();
        var routes = new ArrayList<>(s.routes());
        var starts = new ArrayList<>(in.starts());
        var stays = new ArrayList<>(s.stays());
        Long before, after;
        int multiplier;
        if (change.direction() == Direction.lodging) {
            int night = change.day() - firstNight(plan);
            require(night >= 0 && night < stays.size() && !in.lockedNights().contains(change.day()));
            var row = stays.get(night);
            require(!row.isEmpty() && row.get(0).equals(change.before()));
            before = room(in, change.before(), night).priceCents();
            after = room(in, change.after(), night).priceCents();
            multiplier = plan.roomCount();
            stays.set(night, List.of(change.after()));
        } else {
            int day = change.day() - 1;
            require(day < routes.size() && !in.lockedStops().contains(change.before()));
            var row = new ArrayList<>(routes.get(day));
            require(row.contains(change.before()) && routes.stream().noneMatch(r -> r.contains(change.after())));
            var old = attraction(s, change.before());
            require(!plan.constraints().mustVisit().contains(old.name()));
            before = old.priceCents();
            after = attraction(s, change.after()).priceCents();
            multiplier = plan.people();
            row.set(row.indexOf(change.before()), change.after());
            routes.set(day, row);
            starts.set(day, retime(in, day, row));
        }
        require(before != null && after != null && (before - after) * multiplier == change.savingsCents());
        var updated = new State(s.attractions(), s.hotels(), routes, stays, s.estimates(), s.forecasts(),
                s.weatherSource(), s.queriedAt());
        return new BudgetInput(plan, updated, starts, in.lockedStops(), in.lockedNights(), in.roomPrices());
    }

    private static List<Integer> retime(BudgetInput in, int day, List<String> ids) {
        var stops = new ArrayList<AttractionInfoVO>();
        var fixed = new HashMap<String, Integer>();
        for (String id : ids) {
            var a = attraction(in.state(), id);
            var stop = new AttractionInfoVO();
            stop.setId(id);
            stop.setName(a.name());
            stop.setOpenTime(a.openTime());
            stop.setDescription("建议停留" + a.duration() + "分钟");
            if (a.position() != null) stop.setPosition(a.position().toArray(Double[]::new));
            if (in.lockedStops().contains(id)) fixed.put(id, in.starts().get(day).get(stops.size()));
            stops.add(stop);
        }
        var c = in.plan().constraints();
        TripTiming.project(stops, new TripConstraints(c.pace(), c.group(), c.transport(), c.maxWalkKm(),
                c.mustVisit(), c.avoid(), c.continuousStay()), fixed);
        return stops.stream().map(TripTiming::start).toList();
    }

    /** 新采样时间本身不改变价格依据。即使金额相同，也校验房型、来源、日期和候选。 */
    static List<RefreshSource> changedSources(BudgetInput old, BudgetInput fresh) {
        require(old.plan().equals(fresh.plan()) && old.state().routes().equals(fresh.state().routes())
                && old.state().stays().equals(fresh.state().stays()) && old.starts().equals(fresh.starts())
                && old.lockedNights().equals(fresh.lockedNights()) && old.lockedStops().equals(fresh.lockedStops()));
        var sources = new ArrayList<RefreshSource>();
        var a = old.state();
        var b = fresh.state();
        if (!BudgetIdentity.rooms(old).equals(BudgetIdentity.rooms(fresh))) sources.add(RefreshSource.nightly_room);
        if (!a.attractions().equals(b.attractions())) sources.add(RefreshSource.attractions);
        if (!a.hotels().equals(b.hotels())) sources.add(RefreshSource.hotels);
        if (!a.estimates().equals(b.estimates())) sources.add(RefreshSource.estimates);
        if (!a.forecasts().equals(b.forecasts()) || !a.weatherSource().equals(b.weatherSource())
                || !Objects.equals(a.queriedAt(), b.queriedAt())) sources.add(RefreshSource.weather);
        return sources;
    }
}
