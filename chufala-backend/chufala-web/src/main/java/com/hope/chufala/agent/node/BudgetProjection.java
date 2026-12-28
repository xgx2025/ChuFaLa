package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.common.util.Gcj02DistanceCalculator;
import com.hope.chufala.mapper.AttractionMapper;
import com.hope.chufala.mapper.BudgetRoomMapper;
import com.hope.chufala.mapper.HotelMapper;
import com.hope.chufala.mapper.PlanRunMapper;
import com.hope.chufala.model.dto.TripConstraints;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.vo.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.hope.chufala.agent.node.PythonPlanClient.cents;
import static com.hope.chufala.agent.TravelPlanState.*;

/** 从 Java 业务资料生成试点输入。模型只选编号，原始媒体、预报归属和正式行程均留在 Java。 */
@Component
@RequiredArgsConstructor
public class BudgetProjection {
    private final AttractionMapper places;
    private final HotelMapper hotels;
    private final BudgetRoomMapper rooms;
    private final ForecastService forecasts;
    private final PlanRunMapper clock;

    public record Details(Map<String, String> descriptions, Map<String, String> images,
                          Map<String, String> hotelImages, List<String> credits) {}
    public record Source(State state, Details details) {}
    public record FinalPlan(UserPlanDTO form, String summary, TravelItineraryVO trip) {}

    private static void require(boolean ok) {
        if (!ok) throw new PlanConstraintException("行程增量与业务快照不符");
    }

    public static UserPlanDTO form(Plan p) {
        var r = p.constraints();
        return new UserPlanDTO(p.destination(), p.people(), LocalDate.parse(p.startDate()), p.dayNum(),
                p.preferences(), p.budgetCents() / 100d, p.roomCount(), LocalDate.parse(p.checkIn()),
                LocalDate.parse(p.checkOut()), new TripConstraints(r.pace(), r.group(), r.transport(),
                r.maxWalkKm(), r.mustVisit(), r.avoid(), r.continuousStay()));
    }

    private static Attraction place(AttractionInfoVO a) {
        var v = PythonPlanClient.candidate(a);
        return new Attraction(v.id(), v.name(), v.address(), v.openTime(), v.tags(), v.priceCents(),
                v.position() == null ? null : List.of(v.position()), v.rating(), v.duration(), v.setting());
    }

    private static Hotel hotel(HotelInfoVO h) {
        return new Hotel(h.getId().toString(), h.getName(), cents(h.getPrice()), h.getRating(),
                h.getLongitude() == null || h.getLatitude() == null ? null : List.of(h.getLongitude(), h.getLatitude()));
    }

    private List<AttractionInfoVO> eligible(UserPlanDTO form) {
        return PythonPlanClient.eligible(places.selectAttractionByCity(form.getDestination()), form);
    }

    public Source fetch(Plan p) {
        var form = form(p);
        var a = eligible(form);
        var h = p.checkIn().equals(p.checkOut()) ? List.<HotelInfoVO>of() : hotels.findTripRooms(form);
        if (!h.isEmpty()) {
            // 普通候选查询未扣除所有在途订单。送图前按同一房型逐晚核对，避免推理后才发现缺行。
            var ids = h.stream().map(HotelInfoVO::getId).toList();
            var available = rooms.sample(p, ids).stream().map(RoomPrice::hotelId).collect(Collectors.toSet());
            h = h.stream().filter(v -> available.contains(v.getId().toString())).toList();
        }
        var sky = forecasts.forecasts(p.destination());
        var descriptions = new HashMap<String, String>();
        var images = new HashMap<String, String>();
        var hotelImages = new HashMap<String, String>();
        for (var item : a) {
            if (item.getDescription() != null) descriptions.put(item.getId(), item.getDescription());
            if (item.getImage() != null) images.put(item.getId(), item.getImage());
        }
        for (var item : h) if (item.getImage() != null) hotelImages.put(item.getId().toString(), item.getImage());
        var state = new State(a.stream().map(BudgetProjection::place).toList(),
                h.stream().map(BudgetProjection::hotel).toList(), List.of(), List.of(), TripTiming.estimates(form),
                sky.forecasts().stream().map(f -> new com.hope.chufala.model.dto.budget.BudgetProtocol.Forecast(
                        f.date(), f.dayweather(), f.daytemp(), f.nighttemp())).toList(), sky.source(), sky.queriedAt());
        return new Source(state, new Details(descriptions, images, hotelImages, sky.attributions()));
    }

    private static Double yuan(Long price) { return price == null ? null : price / 100d; }

    private static AttractionInfoVO view(Attraction a, Details details) {
        var v = new AttractionInfoVO();
        v.setId(a.id());
        v.setName(a.name());
        v.setPrice(yuan(a.priceCents()));
        v.setAddress(a.address());
        v.setRating(a.rating());
        v.setTags(a.tags());
        v.setOpenTime(a.openTime());
        if (a.position() != null) v.setPosition(a.position().toArray(Double[]::new));
        if (details != null) {
            v.setImage(details.images().get(a.id()));
            v.setDescription(details.descriptions().get(a.id()));
        }
        if (TripTiming.duration(v) != a.duration()) v.setDescription("建议停留" + a.duration() + "分钟");
        require(TripTiming.setting(v).equals(a.setting()));
        return v;
    }

    private static HotelInfoVO view(Hotel h) {
        var v = new HotelInfoVO();
        v.setId(Long.valueOf(h.id()));
        v.setName(h.name());
        v.setRating(h.rating());
        v.setPrice(yuan(h.priceCents()));
        if (h.position() != null) {
            v.setLongitude(h.position().get(0));
            v.setLatitude(h.position().get(1));
        }
        return v;
    }

    private static Outlook outlook(State s, List<String> credits) {
        return new Outlook(s.queriedAt(), s.forecasts().stream().map(f ->
                new TravelPlanState.Forecast(f.date(), f.dayweather(), f.daytemp(), f.nighttemp())).toList(),
                s.weatherSource(), credits);
    }

    private static State with(State s, List<Attraction> a, List<Hotel> h, List<List<String>> routes,
                              List<List<String>> stays) {
        return new State(a, h, routes, stays, s.estimates(), s.forecasts(), s.weatherSource(), s.queriedAt());
    }

    private static State candidates(Plan p, State s, Candidates c) {
        var selected = new TravelPlanState(CandidateFilter.filter(
                s.attractions().stream().map(a -> view(a, null)).toList(),
                s.hotels().stream().map(BudgetProjection::view).toList(), p.preferences(), p.constraints().mustVisit()));
        var a = selected.candidateAttractions();
        var h = selected.candidateHotels();
        require(a.size() >= p.dayNum() && a.stream().map(AttractionInfoVO::getId).toList().equals(c.attractionIds())
                && h.stream().map(v -> v.getId().toString()).toList().equals(c.hotelIds())
                && a.stream().map(AttractionInfoVO::getName).toList().containsAll(p.constraints().mustVisit()));
        return with(s, a.stream().map(BudgetProjection::place).toList(),
                h.stream().map(BudgetProjection::hotel).toList(), List.of(), List.of());
    }

    private static TravelPlanState assemble(Plan p, State s, List<Schedule> routes, Details details) {
        var form = form(p);
        var source = new TravelPlanState(Map.of(USER_PLAN, form, CANDIDATE_ATTRACTIONS,
                s.attractions().stream().map(a -> view(a, details)).toList()));
        var schedules = routes.stream().map(r -> new ItineraryAssembler.PlanVo.Schedule(
                r.attractionIds(), r.tips())).toList();
        var data = new HashMap<>(ItineraryAssembler.assemble(source, new ItineraryAssembler.PlanVo(schedules)));
        data.put(USER_PLAN, form);
        var state = new TravelPlanState(data);
        var days = state.itinerarySkeleton().getDailySchedules();
        require(days.stream().flatMap(d -> d.getActivities().stream()).map(AttractionInfoVO::getName)
                .toList().containsAll(form.rules().mustVisit()));
        for (var day : days) TripTiming.project(day.getActivities(), form.rules(), Map.of());
        return state;
    }

    private static List<List<Integer>> times(TravelPlanState state) {
        return state.itinerarySkeleton().getDailySchedules().stream()
                .map(d -> d.getActivities().stream().map(TripTiming::start).toList()).toList();
    }

    private static double distance(Attraction a, Hotel h) {
        if (a.position() == null || h.position() == null) return 10;
        return Gcj02DistanceCalculator.calculateDistance(a.position().toArray(Double[]::new),
                h.position().toArray(Double[]::new));
    }

    private static void verifyStays(Plan p, State s, Stays delta) {
        var form = form(p);
        var places = s.attractions().stream().collect(Collectors.toMap(Attraction::id, Function.identity()));
        var expected = new ArrayList<List<String>>();
        for (int day = 1; day < p.dayNum(); day++) {
            if (!form.needsRoom(day)) continue;
            var row = s.routes().get(day - 1);
            var end = places.get(row.get(row.size() - 1));
            var start = places.get(s.routes().get(day).get(0));
            var last = expected.isEmpty() ? List.<String>of() : expected.get(expected.size() - 1);
            expected.add(s.hotels().stream().sorted(Comparator.comparingDouble(h -> distance(end, h)
                    + distance(start, h) - (form.rules().continuousStay() && !last.isEmpty()
                    && h.id().equals(last.get(0)) ? 10 : 0))).limit(3).map(Hotel::id).toList());
        }
        require(expected.equals(delta.stays()) && delta.missing() == (!expected.isEmpty() && s.hotels().isEmpty()));
    }

    /** 纯投影。接管时从已固化输入和已校验增量恢复，不重新查城市候选或调用推理。 */
    public static State advance(StepRequest request, StepDelta delta) {
        var p = request.plan();
        var s = request.state();
        if (delta instanceof Candidates c) return candidates(p, s, c);
        if (delta instanceof TimedRoutes t) {
            require(t.conflictDay() == null && t.repairs().size() == p.dayNum()
                    && t.repairs().stream().allMatch(n -> n >= 0 && n <= 2));
            assemble(p, s, t.schedules(), null);
            return with(s, s.attractions(), s.hotels(), t.schedules().stream()
                    .map(Schedule::attractionIds).toList(), List.of());
        }
        if (delta instanceof Weather w) {
            require(s.weatherSource().equals(w.source()) && s.queriedAt().equals(w.queriedAt())
                    && w.days().size() == p.dayNum());
            for (int i = 0; i < p.dayNum(); i++) {
                var day = new DailyScheduleVO();
                String date = LocalDate.parse(p.startDate()).plusDays(i).toString();
                ForecastService.setForecast(day, date, outlook(s, List.of()));
                require(w.days().get(i).equals(new WeatherDay(date, day.getWeather(), day.getTemperature())));
            }
        } else if (delta instanceof Times t) {
            var routes = s.routes().stream().map(r -> new Schedule(r, List.of())).toList();
            require(t.starts().equals(times(assemble(p, s, routes, null))));
        } else if (delta instanceof Stays stays) {
            verifyStays(p, s, stays);
            return with(s, s.attractions(), s.hotels(), s.routes(), stays.stays());
        } else throw new PlanConstraintException("未知行程步骤");
        return s;
    }

    private List<RoomPrice> sample(Plan p, State s) {
        if (s.hotels().isEmpty()) return List.of();
        return rooms.sample(p, s.hotels().stream().map(h -> Long.valueOf(h.id())).toList());
    }

    public BudgetInput initial(Plan p, State s, Times times) {
        return new BudgetInput(p, s, times.starts(), List.of(), List.of(), sample(p, s));
    }

    /** 只复核原候选。售罄保留原房型引用，显式缺价，不能再作为可订住宿展示。 */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public BudgetInput refresh(BudgetInput old) {
        var p = old.plan();
        var s = old.state();
        var current = eligible(form(p)).stream().map(BudgetProjection::place)
                .collect(Collectors.toMap(Attraction::id, Function.identity()));
        var a = s.attractions().stream().map(v -> current.get(v.id())).toList();
        if (a.contains(null)) return null;
        var prices = new ArrayList<>(sample(p, s));
        var available = prices.stream().map(RoomPrice::hotelId).collect(Collectors.toSet());
        var sampled = java.time.Instant.ofEpochMilli(clock.now()).toString();
        for (var prior : old.roomPrices()) {
            if (!available.contains(prior.hotelId())) {
                prices.add(new RoomPrice(prior.hotelId(), prior.roomId(), prior.date(), null,
                        sampled, "unavailable"));
            }
        }
        return new BudgetInput(p, with(s, a, s.hotels(), s.routes(), s.stays()), old.starts(),
                old.lockedStops(), old.lockedNights(), prices);
    }

    public static FinalPlan finish(BudgetInput input, Draft draft, TimedRoutes initial, Details details) {
        var p = input.plan();
        var s = input.state();
        var routes = new ArrayList<Schedule>();
        for (int i = 0; i < p.dayNum(); i++) {
            var original = initial.schedules().get(i);
            var row = s.routes().get(i);
            routes.add(new Schedule(row, original.attractionIds().equals(row) ? original.tips() : List.of()));
        }
        var state = assemble(p, s, routes, details);
        require(times(state).equals(input.starts()));
        var trip = state.itinerarySkeleton();
        var form = state.userPlan();
        int night = 0;
        for (var day : trip.getDailySchedules()) {
            var date = form.getStartDate().plusDays(day.getDay() - 1).toString();
            ForecastService.setForecast(day, date, outlook(s, details.credits()));
            if (!form.needsRoom(day.getDay())) continue;
            var options = new ArrayList<HotelInfoVO>();
            for (String id : s.stays().get(night++)) {
                var price = input.roomPrices().stream().filter(v -> v.hotelId().equals(id)
                        && v.date().equals(date)).findFirst().orElseThrow();
                if ("unavailable".equals(price.source())) {
                    if (options.isEmpty()) break;
                    continue;
                }
                var h = view(s.hotels().stream().filter(v -> v.id().equals(id)).findFirst().orElseThrow());
                h.setPrice(yuan(price.priceCents()));
                h.setImage(details.hotelImages().get(id));
                options.add(h);
            }
            day.setRecommendHotels(options);
        }
        trip.setPlanning(new TravelItineraryVO.PlanningInfo("budget-lg-v1", "deepseek-flash", "attractions-v1",
                form.getPreferences(), form.rules(), initial.repairs(), List.of(), TripTiming.ranges(form)));
        TripTiming.describe(trip);
        var estimates = List.of("交通费用", "餐饮费用").stream().filter(s.estimates()::containsKey)
                .map(k -> new TripBudget.TravelBudget.Budget(k, yuan(s.estimates().get(k)))).toList();
        var summary = TripBudget.estimate(state, new TripBudget.TravelBudget(estimates));
        var e = draft.estimate();
        require(cents(summary.getTotal()) == e.totalCents() && summary.getMissing().equals(e.missing())
                && summary.getRoomNights() == e.roomNights()
                && summary.getOverBudget().movePointRight(2).longValueExact() == e.overBudgetCents());
        trip.setBudgetSummary(summary);
        trip.setRoomCount(form.getRoomCount());
        trip.setCheckIn(p.checkIn());
        trip.setCheckOut(p.checkOut());
        return new FinalPlan(form, state.masterPlan(), trip);
    }
}
