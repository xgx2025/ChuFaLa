package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/** 仅按已核对的本地候选投影一个差异，不接受外部行程或价格。 */
final class BudgetRevision {
    private BudgetRevision() {}

    record Change(String direction, int day, String before, String after, long savingsCents) {}

    static TravelItineraryVO preview(TravelPlanState state, Change change, Set<String> lockedStops,
                                     Set<Integer> lockedNights, ObjectMapper mapper) {
        var estimates = new TripBudget.TravelBudget(TripTiming.estimates(state.userPlan()).entrySet().stream()
                .map(e -> new TripBudget.TravelBudget.Budget(e.getKey(), e.getValue() / 100.0)).toList());
        var original = TripBudget.estimate(state, estimates);
        require(original.getOverBudget().signum() > 0 && change.savingsCents() > 0);
        var trip = mapper.convertValue(state.itinerarySkeleton(), TravelItineraryVO.class);
        var day = trip.getDailySchedules().stream().filter(d -> d.getDay() == change.day())
                .findFirst().orElseThrow(BudgetRevision::invalid);
        switch (change.direction()) {
            case "lodging" -> {
                require(state.userPlan().needsRoom(day.getDay()) && !lockedNights.contains(day.getDay()));
                var stays = day.getRecommendHotels();
                require(stays != null && !stays.isEmpty() && stays.get(0).getId().toString().equals(change.before()));
                var hotel = state.candidateHotels().stream()
                        .filter(h -> h.getId().toString().equals(change.after()))
                        .findFirst().orElseThrow(BudgetRevision::invalid);
                require(hotel.getName() != null && !hotel.getName().isBlank());
                day.setRecommendHotels(List.of(mapper.convertValue(hotel, HotelInfoVO.class)));
            }
            case "tickets" -> replaceStop(state, change, lockedStops, mapper, trip, day);
            default -> throw invalid();
        }
        var data = new HashMap<>(state.data());
        data.put(TravelPlanState.ITINERARY_SKELETON, trip);
        var updated = TripBudget.estimate(new TravelPlanState(data), estimates);
        var saved = BigDecimal.valueOf(original.getTotal()).subtract(BigDecimal.valueOf(updated.getTotal()));
        require(saved.compareTo(BigDecimal.valueOf(change.savingsCents(), 2)) == 0
                && updated.getMissing().equals(original.getMissing()));
        trip.setBudgetSummary(updated);
        if (trip.getPlanning() != null) TripTiming.describe(trip);
        return trip;
    }

    private static void replaceStop(TravelPlanState state, Change change, Set<String> lockedStops,
                                    ObjectMapper mapper, TravelItineraryVO trip, DailyScheduleVO day) {
        var rules = state.userPlan().rules();
        require(!lockedStops.contains(change.before()) && trip.getDailySchedules().stream()
                .flatMap(d -> d.getActivities().stream()).noneMatch(s -> s.getId().equals(change.after())));
        var route = day.getActivities();
        var old = route.stream().filter(s -> s.getId().equals(change.before()))
                .findFirst().orElseThrow(BudgetRevision::invalid);
        require(!rules.mustVisit().contains(old.getName()));
        var replacement = state.candidateAttractions().stream().filter(s -> s.getId().equals(change.after()))
                .findFirst().orElseThrow(BudgetRevision::invalid);
        require(replacement.getName() != null && !replacement.getName().isBlank());
        var fixed = new HashMap<String, Integer>();
        for (var stop : route) {
            if (lockedStops.contains(stop.getId())) {
                require(stop.getVisit() != null);
                fixed.put(stop.getId(), TripTiming.start(stop));
            }
        }
        route.set(route.indexOf(old), mapper.convertValue(replacement, AttractionInfoVO.class));
        TripTiming.project(route, rules, fixed);
    }

    private static void require(boolean valid) {
        if (!valid) throw invalid();
    }

    private static PlanConstraintException invalid() {
        return new PlanConstraintException("无法按当前候选和费用核实这项预算调整");
    }
}
