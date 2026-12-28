package com.hope.chufala.model.dto.budget;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hope.chufala.model.dto.budget.BudgetContract.*;

/** Java 与 Python 内部图协议。所有结果只是待 Java 复核的增量，不能代表已写入历史。 */
public final class BudgetProtocol {
    private BudgetProtocol() {}

    private static void protocol(String workflowVersion, int schemaVersion, String graphRevision) {
        workflow(workflowVersion);
        require(schemaVersion == 2 && "budget-pilot-2".equals(graphRevision));
    }

    private static void digest(String value) {
        require(value != null && value.matches("[a-f0-9]{64}"));
    }

    private static void reference(String value) {
        require(value != null && value.matches("[A-Za-z0-9_.:-]{1,128}"));
    }

    public record GraphCapabilities(String workflowVersion, int schemaVersion, String graphRevision,
                                    String boot, boolean storageReady) {
        public GraphCapabilities {
            protocol(workflowVersion, schemaVersion, graphRevision);
            require(boot.matches("[a-f0-9]{32}"));
        }
    }

    public record Operation(String taskId, String workflowVersion, int schemaVersion, String graphRevision,
                            int epoch, String operationId, Step stepId, String inputDigest) {
        public Operation {
            protocol(workflowVersion, schemaVersion, graphRevision);
            uuid(taskId);
            uuid(operationId);
            digest(inputDigest);
            require(epoch > 0 && stepId != null);
        }
    }

    public record GraphRef(int graphGeneration, String threadId,
                           @JsonProperty(required = true) String expectedCheckpointId, int baseDraftVersion) {
        public GraphRef {
            uuid(threadId);
            require(graphGeneration > 0 && baseDraftVersion >= 0
                    && (expectedCheckpointId == null) == (baseDraftVersion == 0));
            if (expectedCheckpointId != null) reference(expectedCheckpointId);
        }
    }

    public record Plan(String destination, String startDate, int dayNum, int people, int roomCount,
                       List<String> preferences, Rules constraints, String checkIn, String checkOut,
                       long budgetCents) {
        public Plan {
            if (constraints == null) constraints = new Rules(null, null, null, null, null, null, false);
            InteractivePlan.checkPlan(destination, startDate, dayNum, people, roomCount, preferences, checkIn, checkOut);
            require(budgetCents >= 0 && budgetCents <= 9_999_999_900L);
        }
    }

    public record Attraction(String id, String name, String address, String openTime, String tags,
                             @JsonProperty(required = true) Long priceCents,
                             List<Double> position, String rating, Integer duration, String setting) {
        public Attraction {
            BudgetContract.id(id);
            if (duration == null) duration = 60;
            if (setting == null) setting = "unknown";
            require(duration >= 1 && duration <= 720 && Set.of("indoor", "outdoor", "unknown").contains(setting));
            if (priceCents != null) money(priceCents);
            if (position != null) require(position.size() == 2);
        }
    }

    public record Hotel(String id, String name, @JsonProperty(required = true) Long priceCents,
                        String rating, List<Double> position) {
        public Hotel {
            BudgetContract.id(id);
            if (priceCents != null) money(priceCents);
            if (position != null) require(position.size() == 2);
        }
    }

    public record Forecast(String date, String dayweather, String daytemp, String nighttemp) {}

    public record State(List<Attraction> attractions, List<Hotel> hotels, List<List<String>> routes,
                        List<List<String>> stays, Map<String, Long> estimates, List<Forecast> forecasts,
                        String weatherSource, @JsonProperty(required = true) String queriedAt) {
        public State {
            require(attractions != null && hotels != null && routes != null && stays != null && forecasts != null);
            require(Set.of("和风天气", "高德地图 MCP").contains(weatherSource));
            estimates = estimates == null ? Map.of() : Map.copyOf(estimates);
            require(Set.of("交通费用", "餐饮费用").containsAll(estimates.keySet()));
            estimates.values().forEach(BudgetContract::money);
            for (var row : routes) row.forEach(BudgetContract::id);
            for (var row : stays) row.forEach(BudgetContract::id);
        }
    }

    public record RoomPrice(String hotelId, String roomId, String date, @JsonProperty(required = true) Long priceCents, String sampledAt,
                            String source) {
        public RoomPrice {
            id(hotelId);
            id(roomId);
            LocalDate.parse(date);
            if (priceCents != null) money(priceCents);
            instant(sampledAt);
            text(source);
        }
    }

    public record BudgetInput(Plan plan, State state, List<List<Integer>> starts, List<String> lockedStops,
                              List<Integer> lockedNights, List<RoomPrice> roomPrices) {
        public BudgetInput {
            var stops = state.attractions.stream().map(Attraction::id).collect(Collectors.toSet());
            var hotels = state.hotels.stream().map(Hotel::id).collect(Collectors.toSet());
            require(stops.size() == state.attractions.size() && stops.size() <= 50
                    && hotels.size() == state.hotels.size() && hotels.size() <= 20);
            require(state.routes.size() == plan.dayNum && starts.size() == plan.dayNum);
            var used = new HashSet<String>();
            for (int day = 0; day < plan.dayNum; day++) {
                var row = state.routes.get(day);
                require(!row.isEmpty() && row.size() <= 6 && starts.get(day).size() == row.size()
                        && starts.get(day).stream().allMatch(m -> m >= 0 && m < 1440));
                for (String stop : row) require(stops.contains(stop) && used.add(stop));
            }
            require(used.containsAll(lockedStops));
            LocalDate in = LocalDate.parse(plan.checkIn);
            long first = ChronoUnit.DAYS.between(LocalDate.parse(plan.startDate), in) + 1;
            long nights = ChronoUnit.DAYS.between(in, LocalDate.parse(plan.checkOut));
            require(state.stays.size() == nights && lockedNights.stream().allMatch(n -> n >= first && n < first + nights));
            for (var row : state.stays) {
                require(row.isEmpty() == hotels.isEmpty() && row.size() <= 5
                        && hotels.containsAll(row) && row.stream().distinct().count() == row.size());
            }
            var seen = new HashSet<String>();
            for (var price : roomPrices) {
                require(hotels.contains(price.hotelId) && price.date.compareTo(plan.checkIn) >= 0
                        && price.date.compareTo(plan.checkOut) < 0 && seen.add(price.hotelId + ":" + price.date));
            }
            require(seen.size() == hotels.size() * nights);
        }
    }

    private static void request(Operation op, long deadline, GraphRef graph) {
        require((op.stepId == Step.Budget) == (graph != null) && deadline > 0 && deadline <= 9_007_199_254_740_991L);
    }

    public record StepRequest(Operation operation, long deadlineEpochMs, Plan plan, State state) {
        public StepRequest {
            request(operation, deadlineEpochMs, null);
            require(plan != null && state != null);
        }
    }

    public record StartRequest(Operation operation, long deadlineEpochMs, GraphRef graph, BudgetInput snapshot) {
        public StartRequest {
            request(operation, deadlineEpochMs, graph);
            require(graph != null && graph.expectedCheckpointId == null && snapshot != null);
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({@JsonSubTypes.Type(value = Choose.class, name = "choose"),
            @JsonSubTypes.Type(value = Refresh.class, name = "refresh")})
    public sealed interface Command permits Choose, Refresh {}

    public record Choose(String interruptId, String interactionId, String previewDigest,
                         String checkedAt, String evidenceDigest) implements Command {
        public Choose {
            reference(interruptId);
            uuid(interactionId);
            digest(previewDigest);
            digest(evidenceDigest);
            instant(checkedAt);
        }
    }

    public record Refresh(String interruptId, String invalidatedInteractionId, BudgetInput snapshot) implements Command {
        public Refresh {
            uuid(invalidatedInteractionId);
            reference(interruptId);
            require(snapshot != null);
        }
    }

    public record ResumeRequest(Operation operation, long deadlineEpochMs, GraphRef graph, Command command) {
        public ResumeRequest {
            request(operation, deadlineEpochMs, graph);
            require(graph != null && graph.expectedCheckpointId != null && command != null);
        }
    }

    public record InspectRequest(Operation operation, long deadlineEpochMs, GraphRef graph) {
        public InspectRequest { request(operation, deadlineEpochMs, graph); }
    }

    public record StopRequest(Operation operation, long deadlineEpochMs, GraphRef graph) {
        public StopRequest { request(operation, deadlineEpochMs, graph); }
    }

    public record Draft(int draftVersion, int revisionCount, String draftDigest,
                        @JsonProperty(required = true) Change delta, Estimate estimate) {
        public Draft {
            digest(draftDigest);
            require(draftVersion > revisionCount && revisionCount >= 0 && revisionCount <= 2
                    && (delta == null || revisionCount > 0) && estimate != null);
        }
    }

    public record Preview(@JsonProperty(required = true) Change change, String previewDigest) {
        public Preview { digest(previewDigest); }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
    @JsonSubTypes({@JsonSubTypes.Type(Candidates.class), @JsonSubTypes.Type(TimedRoutes.class),
            @JsonSubTypes.Type(Weather.class), @JsonSubTypes.Type(Times.class), @JsonSubTypes.Type(Stays.class)})
    public sealed interface StepDelta permits Candidates, TimedRoutes, Weather, Times, Stays {}

    public record Candidates(List<String> attractionIds, List<String> hotelIds) implements StepDelta {
        public Candidates {
            attractionIds.forEach(BudgetContract::id);
            hotelIds.forEach(BudgetContract::id);
        }
    }
    public record Schedule(List<String> attractionIds, List<String> tips) {
        public Schedule {
            require(!attractionIds.isEmpty() && attractionIds.size() <= 6);
            attractionIds.forEach(BudgetContract::id);
        }
    }
    public record TimedRoutes(List<Schedule> schedules, List<Integer> repairs, Integer conflictDay) implements StepDelta {
        public TimedRoutes {
            schedules = List.copyOf(schedules);
            repairs = List.copyOf(repairs);
        }
    }
    public record WeatherDay(String date, String weather, String temperature) {}
    public record Weather(String source, String queriedAt, List<WeatherDay> days) implements StepDelta {
        public Weather {
            require(Set.of("和风天气", "高德地图 MCP").contains(source) && queriedAt != null);
            days = List.copyOf(days);
        }
    }
    public record Times(List<List<Integer>> starts) implements StepDelta {
        public Times { starts = starts.stream().map(List::copyOf).toList(); }
    }
    public record Stays(List<List<String>> stays, boolean missing) implements StepDelta {
        public Stays { stays.forEach(row -> row.forEach(BudgetContract::id)); }
    }
    public record Usage(@JsonProperty(required = true) Integer inputTokens,
                        @JsonProperty(required = true) Integer outputTokens) {
        public Usage {
            require((inputTokens == null || inputTokens >= 0) && (outputTokens == null || outputTokens >= 0));
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({@JsonSubTypes.Type(value = StepDone.class, name = "STEP_DONE"),
            @JsonSubTypes.Type(value = Interrupted.class, name = "INTERRUPTED"),
            @JsonSubTypes.Type(value = Ready.class, name = "READY_TO_SAVE"),
            @JsonSubTypes.Type(value = NoSolution.class, name = "NO_SOLUTION")})
    public sealed interface Outcome permits StepDone, Interrupted, Ready, NoSolution {}

    public record StepDone(StepDelta delta) implements Outcome {}

    public record Interrupted(Draft draft, String interruptId, WaitReason reason, List<Preview> options,
                              @JsonProperty(required = true) RefreshDiff refresh) implements Outcome {
        public Interrupted {
            reference(interruptId);
            options = List.copyOf(options);
            checkWait(reason, draft.estimate, draft.revisionCount, options.stream().map(Preview::change).toList(),
                    draft.draftVersion, refresh);
            require(refresh == null || draft.delta == null);
            require(options.stream().map(Preview::previewDigest).distinct().count() == options.size());
        }
    }

    public enum SaveReason { within_estimate, accepted, price_confirmed }

    public record Ready(SaveReason reason, Draft draft) implements Outcome {
        public Ready {
            require(reason != null && (reason == SaveReason.accepted) == draft.estimate.needsAcceptance());
            require(reason == SaveReason.within_estimate || draft.delta == null);
            require(reason != SaveReason.price_confirmed || draft.draftVersion > draft.revisionCount + 1);
        }
    }

    public record NoSolution(String reason) implements Outcome {
        public NoSolution { require(Set.of("no_legal_route", "insufficient_candidates").contains(reason)); }
    }

    public record OperationResult(Operation operation, @JsonProperty(required = true) GraphRef graph,
                                  @JsonProperty(required = true) String checkpointId,
                                  @JsonProperty(required = true) Usage usage, Outcome outcome) {
        public OperationResult {
            Step step = operation.stepId;
            require(outcome != null && (usage == null || step == Step.PlanItinerary));
            if (step == Step.Budget) {
                reference(checkpointId);
                require(graph != null && !checkpointId.equals(graph.expectedCheckpointId) && !(outcome instanceof StepDone));
                if (!(outcome instanceof NoSolution)) {
                    boolean accepted = outcome instanceof Ready r && r.reason != SaveReason.within_estimate;
                    Draft draft = outcome instanceof Ready r ? r.draft : ((Interrupted) outcome).draft;
                    boolean reissued = outcome instanceof Interrupted && draft.delta == null
                            && draft.draftVersion == graph.baseDraftVersion;
                    if (!reissued && outcome instanceof Interrupted wait)
                        require((wait.refresh != null) == (graph.baseDraftVersion > 0 && draft.delta == null));
                    if (outcome instanceof Ready && graph.baseDraftVersion > 0) require(accepted || draft.delta != null);
                    require(draft.draftVersion == graph.baseDraftVersion + (accepted || reissued ? 0 : 1)
                            && (graph.baseDraftVersion > 0 || draft.delta == null));
                }
            } else {
                require(graph == null && checkpointId == null);
                require(outcome instanceof NoSolution || outcome instanceof StepDone done && switch (step) {
                    case FetchCandidates -> done.delta instanceof Candidates;
                    case PlanItinerary -> done.delta instanceof TimedRoutes;
                    case WeatherInquiry -> done.delta instanceof Weather;
                    case DistanceCalculation -> done.delta instanceof Times;
                    case RecommendHotel -> done.delta instanceof Stays;
                    default -> false;
                });
            }
        }
    }

    public enum InspectionStatus { NOT_FOUND, IN_FLIGHT, FOUND, UNKNOWN }

    public record Inspection(InspectionStatus status, Operation operation, GraphRef graph, OperationResult result) {
        public Inspection {
            require(status != null && (operation.stepId == Step.Budget) == (graph != null));
            require((status == InspectionStatus.FOUND) == (result != null));
            if (result != null) require(operation.equals(result.operation) && Objects.equals(graph, result.graph));
        }
    }

    public record StopReceipt(Operation operation, GraphRef graph, String delivery) {
        public StopReceipt {
            require((operation.stepId == Step.Budget) == (graph != null));
            require(Set.of("signalled", "not_running").contains(delivery));
        }
    }

    public enum ErrorCode {
        unauthorized(401), wrong_owner(409), in_flight(409), stale_parent(409),
        invalid_request(422), unavailable(503), deadline(504);

        public final int httpStatus;

        ErrorCode(int httpStatus) {
            this.httpStatus = httpStatus;
        }
    }

    public record InternalError(ErrorCode error) {
        public InternalError { require(error != null); }
    }
}
