package com.hope.chufala.agent.node;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.agent.PlanExecution;
import com.hope.chufala.agent.PythonEndpoints;
import com.hope.chufala.agent.AiEvents;
import com.hope.chufala.agent.PlanStep;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.TravelPlanState.Forecast;
import com.hope.chufala.agent.TravelPlanState.Outlook;
import com.hope.chufala.model.dto.TripConstraints;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.util.concurrent.CompletableFuture;
import com.hope.chufala.agent.node.TripBudget.TravelBudget;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IHotelService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;


/** Java 批量提供工具数据，Python 返回当前节点的增量。展示资料与核算价格只取 Java 快照。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PythonPlanClient {
    private final IAttractionService attractions;
    private final IHotelService hotels;
    private final ForecastService weather;
    private final RedisPlanTaskStore tasks;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    @Value("${ai.internal.url:http://127.0.0.1:8010}")
    private String url;
    @Value("${ai.internal.token:}")
    private String token;
    @org.springframework.beans.factory.annotation.Autowired
    private PythonEndpoints endpoints;

    private boolean pooled() {
        return endpoints != null && endpoints.enabled();
    }

    private PythonEndpoints.Binding owner(PlanExecution run) throws Unavailable, InterruptedException {
        if (!pooled()) return null;
        try {
            String key = tasks.pythonOwner(run);
            if (key == null) key = tasks.bindPython(run, endpoints.choose("plan").key());
            var binding = endpoints.resolve(key);
            AiEvents.record("owner", "plan", run.id(), run.attempt(), "instance", binding.alias());
            return binding;
        } catch (IOException unavailable) {
            throw new Unavailable();
        }
    }

    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> {
                for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();
    record Usage(Integer inputTokens, Integer outputTokens) {}
    static Long cents(Double yuan) {
        if (yuan == null || !Double.isFinite(yuan) || yuan < 0) return null;
        return BigDecimal.valueOf(yuan).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }


    record Key(String taskId, int attempt) {}
    record Plan(String destination, String startDate, int dayNum, int people, long budgetCents,
                List<String> preferences, int roomCount, String checkIn, String checkOut, TripConstraints constraints) {}
    public record Attraction(String id, String name, String address, String openTime, String tags,
                      Long priceCents, Double[] position, String rating, int duration, String setting) {}
    record Hotel(String id, String name, Long priceCents, String rating, Double[] position) {}
    record Ordered(List<ItineraryAssembler.PlanVo.Schedule> schedules, List<Integer> repairs, Integer conflictDay) {}
    record State(List<Attraction> attractions, List<Hotel> hotels, List<List<String>> routes,
                 List<List<String>> stays, List<Forecast> forecasts, String queriedAt, String weatherSource,
                 Map<String, Long> estimates) {}
    record Request(String taskId, int attempt, String workflowVersion, int schemaVersion, String stepId,
                   long deadlineEpochMs, Plan plan, State state) {}
    record Response(String taskId, int attempt, String workflowVersion, int schemaVersion, String stepId,
                    String nextStep, String stage, JsonNode state, Usage usage) {}
    record Candidates(List<String> attractionIds, List<String> hotelIds) {}
    record WeatherDay(String date, String weather, String temperature) {}
    record Weather(String source, String queriedAt, List<WeatherDay> days) {}
    record Times(List<List<Integer>> starts) {}
    record Stays(List<List<String>> stays, boolean missing) {}
    record Amount(String category, long amountCents) {}
    record Budget(List<Amount> breakdown, long totalCents, long overBudgetCents, List<String> missing,
                  int roomNights, boolean hotelAdjusted, List<List<String>> stays, String suggestion) {}

    private URI endpoint() throws Unavailable {
        try {
            var base = URI.create(url);
            if (base.getHost() == null || base.getUserInfo() != null || base.getFragment() != null
                    || base.getQuery() != null || !List.of("http", "https").contains(base.getScheme())
                    || !token.matches("[!-~]+")) throw new Unavailable();
            return base;
        } catch (IllegalArgumentException invalid) {
            throw new Unavailable();
        }
    }

    private HttpRequest post(String action, Object data, long timeout, PythonEndpoints.Binding route) throws IOException {
        var base = route == null ? endpoint() : route.base();
        if (timeout <= 0) throw new IOException("内部服务已超时");
        var builder = HttpRequest.newBuilder(base.resolve("/internal/v1/plans/" + action));
        if (route != null) builder.header(PythonEndpoints.HEADER, route.boot());
        return builder
                .timeout(Duration.ofMillis(timeout))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(data))).build();
    }

    public record Change(String planId, int baseVersion, int day, String window, List<Attraction> route,
                         Map<String, Integer> starts, List<String> locked, List<String> used,
                         List<Attraction> candidates, TripConstraints rules) {}
    public record Proposal(String planId, int baseVersion, int day, String window, List<String> ids, String reason) {}

    public Proposal propose(Change change) throws IOException, InterruptedException {
        var route = pooled() ? endpoints.choose("propose") : null;
        var response = http.send(post("propose", change, 10000, route), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IOException("调整服务暂不可用");
        var proposal = JSON.readValue(response.body(), Proposal.class);
        require(change.planId().equals(proposal.planId()) && change.baseVersion() == proposal.baseVersion()
                && change.day() == proposal.day() && change.window().equals(proposal.window()));
        return proposal;
    }

    public void stop(PlanExecution run) {
        try {
            var route = pooled() ? endpoints.resolve(tasks.pythonOwner(run)) : null;
            var request = post("stop", new Key(run.id(), run.attempt()), 2000, route);
            http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).whenComplete((reply, error) -> {
                if (error != null || reply.statusCode() != 200) {
                    stopFailed(run);
                    return;
                }
                try {
                    var ack = JSON.readTree(reply.body());
                    if (ack == null || !"stopped".equals(ack.path("status").asText())) {
                        stopFailed(run);
                        return;
                    }
                    String state = ack.path("delivery").asText();
                    AiEvents.record("signal", "plan", run.id(), run.attempt(), "stage", "/stop",
                            "status", List.of("registered", "signalled").contains(state) ? state : "stopped");
                } catch (IOException invalid) {
                    stopFailed(run);
                }
            });
        } catch (Exception ex) {
            stopFailed(run);
        }
    }

    private void stopFailed(PlanExecution run) {
        AiEvents.record("signal", "plan", run.id(), run.attempt(), "stage", "/stop", "status", "unconfirmed");
        log.warn("停止通知未确认 taskId={}, attempt={}", run.id(), run.attempt());
    }

    public static Attraction candidate(AttractionInfoVO a) {
        return new Attraction(a.getId(), a.getName(), a.getAddress(), a.getOpenTime(), a.getTags(),
                cents(a.getPrice()), position(a), a.getRating(), TripTiming.duration(a), TripTiming.setting(a));
    }

    private static List<AttractionInfoVO> eligible(List<AttractionInfoVO> all, UserPlanDTO plan) {
        var rules = plan.rules();
        var result = all.stream().filter(a -> a.getName() != null && !rules.avoid().contains(a.getName()))
                .toList();
        for (var name : rules.mustVisit()) {
            if (result.stream().filter(a -> name.equals(a.getName())).count() != 1)
                throw new PlanConstraintException("请核对必去景点全名和城市：" + name + " 未找到或有重名");
        }
        return result;
    }

    public Map<String, Object> advance(PlanExecution run, TravelPlanState state, long deadline) throws Exception {
        if (!pooled()) endpoint(); // 缺少配置时不查询候选或天气。
        var route = owner(run);
        var step = PlanStep.valueOf(run.step());
        var plan = state.userPlan();
        var places = state.candidateAttractions();
        var lodging = state.candidateHotels();
        Outlook cast = state.outlook();
        if (step == PlanStep.FetchCandidates) {
            var weatherCall = CompletableFuture.supplyAsync(() -> weather.forecasts(plan.getDestination()));
            var rooms = CompletableFuture.supplyAsync(() -> plan.getCheckIn().equals(plan.getCheckOut())
                    ? List.<HotelInfoVO>of() : hotels.findTripRooms(plan));
            places = attractions.queryAttractionByCity(plan.getDestination()).stream()
                    .filter(a -> a.getId() != null && !a.getId().isBlank()).toList();
            tasks.checkRunning(run);
            lodging = rooms.get()
                    .stream().filter(h -> h.getId() != null).toList();
            places = eligible(places, plan);
            cast = weatherCall.get();
        }
        var days = state.itinerarySkeleton() == null ? List.<DailyScheduleVO>of() : state.itinerarySkeleton().getDailySchedules();
        var input = new State(places.stream().map(PythonPlanClient::candidate).toList(),
                lodging.stream().map(h -> new Hotel(h.getId().toString(), h.getName(), cents(h.getPrice()), h.getRating(),
                        h.getLongitude() == null || h.getLatitude() == null ? null : new Double[]{h.getLongitude(),h.getLatitude()})).toList(),
                days.stream().map(day -> day.getActivities().stream().map(AttractionInfoVO::getId).toList()).toList(),
                step == PlanStep.CalculateBudget ? selected(state) : List.of(), cast == null ? List.of() : cast.forecasts(),
                cast == null ? null : cast.queriedAt(), cast == null ? ForecastService.SOURCE : cast.source(),
                TripTiming.estimates(plan));
        var request = new Request(run.id(), run.attempt(), state.workflow(), 1, run.step(), deadline,
                new Plan(plan.getDestination(), plan.getStartDate().toString(), plan.getDayNum(), plan.getPeople(),
                        cents(plan.getBudget()), plan.getPreferences(), plan.getRoomCount(),
                        plan.getCheckIn().toString(), plan.getCheckOut().toString(), plan.rules()), input);
        tasks.checkRunning(run);
        var delta = call(request, step, route);
        switch (step) {
            case FetchCandidates -> {
                var ids = JSON.treeToValue(delta, Candidates.class);
                var checked = CandidateFilter.filter(places, lodging, plan.getPreferences(), plan.rules().mustVisit());
                var snapshot = new TravelPlanState(checked);
                require(snapshot.candidateAttractions().stream().map(AttractionInfoVO::getId).toList().equals(ids.attractionIds())
                        && snapshot.candidateHotels().stream().map(h -> h.getId().toString()).toList().equals(ids.hotelIds()));
                for (var name : plan.rules().mustVisit()) {
                    if (snapshot.candidateAttractions().stream().noneMatch(a -> name.equals(a.getName())))
                        throw new PlanConstraintException("必去景点 " + name + " 闭馆、开放时段不明或未进入候选，请核实日期和开放时间");
                }
                var saved = new java.util.HashMap<>(checked);
                saved.put("outlook", cast);
                return saved;
            }
            case PlanItinerary -> {
                var order = JSON.treeToValue(delta, Ordered.class);
                if (order.conflictDay() != null) throw new PlanConstraintException("第" + order.conflictDay()
                        + "天开放时段、停留、坐标或交通约束冲突。"
                        + (plan.rules().mustVisit().isEmpty() ? "" : "必去项 " + String.join("、", plan.rules().mustVisit()) + " 已保留。")
                        + "请核实坐标、换站或改日");
                require(order.repairs().size() == plan.getDayNum() && order.repairs().stream().allMatch(n -> n >= 0 && n <= 2));
                var assembled = ItineraryAssembler.assemble(state, new ItineraryAssembler.PlanVo(order.schedules()));
                var trip = (TravelItineraryVO) assembled.get(TravelPlanState.ITINERARY_SKELETON);
                require(trip.getDailySchedules().stream().flatMap(d -> d.getActivities().stream())
                        .map(AttractionInfoVO::getName).toList().containsAll(plan.rules().mustVisit()));
                for (var day : trip.getDailySchedules()) TripTiming.project(day.getActivities(), plan.rules(), Map.of());
                trip.setPlanning(new TravelItineraryVO.PlanningInfo(state.workflow(), "deepseek-flash", "attractions-v1",
                        plan.getPreferences(), plan.rules(), order.repairs(), List.of(), TripTiming.ranges(plan)));
                return assembled;
            }
            case WeatherInquiry -> applyWeather(state, input, JSON.treeToValue(delta, Weather.class));
            case DistanceCalculation -> {
                var times = JSON.treeToValue(delta, Times.class);
                require(days.stream().map(d -> d.getActivities().stream().map(TripTiming::start).toList()).toList()
                        .equals(times.starts()));
            }
            case RecommendHotel -> applyHotels(state, JSON.treeToValue(delta, Stays.class));
            case CalculateBudget -> {
                var budget = JSON.treeToValue(delta, Budget.class);
                for (var entry : input.estimates().entrySet())
                    require(budget.breakdown().contains(new Amount(entry.getKey(), entry.getValue())));
                TripTiming.describe(state.itinerarySkeleton());
                applyBudget(state, budget);
            }
            default -> throw new IllegalStateException();
        }
        return Map.of(TravelPlanState.ITINERARY_SKELETON, state.itinerarySkeleton());
    }

    /** 连接中断时可从最后确认的步骤恢复。模型错误、业务约束和协议错误不自动重试。 */
    public static final class Unavailable extends IOException {}

    private static String errorCode(byte[] body) {
        try {
            JsonNode data = JSON.readTree(body);
            return data == null ? "" : data.path("error").asText();
        } catch (IOException ignored) {
            return "";
        }
    }

    private JsonNode call(Request request, PlanStep step, PythonEndpoints.Binding route) throws Exception {
        long start = System.currentTimeMillis();
        var usage = new Usage(null, null);
        String prompt = step == PlanStep.PlanItinerary ? "attractions-v1" : null;
        String failure = "transport";
        try {
            var outbound = post("advance", request, request.deadlineEpochMs() - start, route);
            HttpResponse<byte[]> response;
            try {
                response = http.send(outbound, HttpResponse.BodyHandlers.ofByteArray());
            } catch (IOException disconnected) {
                throw new Unavailable();
            }
            if (response.statusCode() != 200) {
                failure = "http_" + response.statusCode();
                if (response.statusCode() == 503) {
                    if (errorCode(response.body()).equals("not_configured")) throw new IOException("规划配置缺失");
                    throw new Unavailable();
                }
                if (route != null && response.statusCode() == 409 && errorCode(response.body()).equals("wrong_owner")) {
                    throw new Unavailable();
                }
                if (response.statusCode() == 502) {
                    switch (JSON.readTree(response.body()).path("error").asText()) {
                        case "insufficient_attractions" -> throw new PlanConstraintException("开放景点不足以安排每日不重复的路线");
                        case "opening_hours" -> throw new PlanConstraintException("景点开放时间缺失或与游览顺序冲突");
                    }
                }
                throw new IOException("规划服务调用失败");
            }
            failure = "invalid_response";
            var reply = JSON.readValue(response.body(), Response.class);
            require(request.taskId().equals(reply.taskId()) && request.attempt() == reply.attempt()
                    && request.workflowVersion().equals(reply.workflowVersion()) && request.schemaVersion() == reply.schemaVersion()
                    && request.stepId().equals(reply.stepId()) && step.next().name().equals(reply.nextStep())
                    && step.stage.equals(reply.stage()) && reply.state().isObject());
            if (prompt != null) {
                usage = reply.usage();
                require(usage != null && (usage.inputTokens() == null || usage.inputTokens() >= 0)
                        && (usage.outputTokens() == null || usage.outputTokens() >= 0));
            }
            failure = "none";
            return reply.state();
        } finally {
            if (prompt != null) {
                log.info("plan_model taskId={} node={} model=deepseek-flash promptVersion={} inputTokens={} "
                                + "outputTokens={} elapsedMs={} failure={} attempt={}",
                        request.taskId(), step, prompt, usage == null ? null : usage.inputTokens(),
                        usage == null ? null : usage.outputTokens(), System.currentTimeMillis() - start, failure, request.attempt());
            }
        }
    }

    private static Double[] position(AttractionInfoVO place) {
        return place.getLongitude() != null && place.getLatitude() != null
                ? new Double[]{place.getLongitude(), place.getLatitude()} : place.getPosition();
    }

    private static void applyWeather(TravelPlanState state, State input, Weather forecast) {
        require(input.weatherSource().equals(forecast.source()) && input.queriedAt().equals(forecast.queriedAt())
                && forecast.days().size() == state.userPlan().getDayNum());
        for (var day : state.itinerarySkeleton().getDailySchedules()) {
            var cast = forecast.days().get(day.getDay() - 1);
            require(state.userPlan().getStartDate().plusDays(day.getDay() - 1).toString().equals(cast.date()));
            var match = input.forecasts().stream().filter(f -> f.date().equals(cast.date())).findFirst();
            require(match.map(Forecast::dayweather).orElse("暂无预报").equals(cast.weather())
                    && java.util.Objects.equals(match.map(f -> f.nighttemp() + "～" + f.daytemp() + "℃").orElse(null),
                    cast.temperature()));
            ForecastService.setForecast(day, cast.date(), state.outlook());
        }
    }

    private static List<DailyScheduleVO> nights(TravelPlanState state) {
        return state.itinerarySkeleton().getDailySchedules().stream()
                .filter(day -> state.userPlan().needsRoom(day.getDay())).toList();
    }

    private static List<List<String>> selected(TravelPlanState state) {
        return nights(state).stream().map(d -> d.getRecommendHotels() == null ? List.<String>of()
                : d.getRecommendHotels().stream().map(h -> h.getId().toString()).toList()).toList();
    }

    private static void applyHotels(TravelPlanState state, Stays stays) {
        var days = nights(state);
        var options = state.candidateHotels().stream()
                .collect(Collectors.toMap(h -> h.getId().toString(), Function.identity()));
        require(stays.missing() == (!days.isEmpty() && options.isEmpty()) && stays.stays().size() == days.size());
        if (options.isEmpty()) {
            require(stays.stays().stream().allMatch(List::isEmpty));
            return;
        }
        var choices = stays.stays().stream().map(ids -> new HotelAssignment.DailyHotel(ids, List.of())).toList();
        HotelAssignment.assign(days, options, new HotelAssignment.HotelList(choices));
    }

    static void applyBudget(TravelPlanState state, Budget budget) {
        var estimates = budget.breakdown().stream()
                .filter(a -> List.of("交通费用", "餐饮费用").contains(a.category()))
                .map(a -> new TravelBudget.Budget(a.category(), a.amountCents() / 100.0)).toList();
        var checked = TripBudget.calculate(state, new TravelBudget(estimates));
        require(cents(checked.getTotal()) == budget.totalCents()
                && checked.getOverBudget().movePointRight(2).longValueExact() == budget.overBudgetCents()
                && checked.getRoomNights() == budget.roomNights() && checked.isHotelAdjusted() == budget.hotelAdjusted()
                && checked.getMissing().equals(budget.missing()) && selected(state).equals(budget.stays())
                && checked.getBreakdown().stream().map(i -> new Amount(i.getCategory(), cents(i.getAmount())))
                        .toList().equals(budget.breakdown())
                && (budget.overBudgetCents() > 0 ? "可提高预算或缩短住宿" : "").equals(budget.suggestion()));
        state.itinerarySkeleton().setBudgetSummary(checked);
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("规划服务返回与当前步骤或业务快照不符");
    }
}
