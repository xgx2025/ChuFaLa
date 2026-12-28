package com.hope.chufala.model.dto.budget;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static com.hope.chufala.model.dto.budget.BudgetContract.*;

/** 浏览器与 Java 的独立试点契约。身份来自登录上下文，DTO 不接受主体、图指针或自报价。 */
public final class InteractivePlan {
    private InteractivePlan() {}

    public record Form(String destination, String startDate, int dayNum, int people,
                       int roomCount, List<String> preferences, Rules constraints,
                       String checkIn, String checkOut, BigDecimal budget) {
        public Form {
            if (constraints == null) constraints = new Rules(null, null, null, null, null, null, false);
            checkPlan(destination, startDate, dayNum, people, roomCount, preferences, checkIn, checkOut);
            require(budget != null && budget.signum() >= 0 && budget.compareTo(BigDecimal.valueOf(99_999_999)) <= 0
                    && budget.stripTrailingZeros().scale() <= 2);
        }

        public long budgetCents() {
            return budget.movePointRight(2).longValueExact();
        }
    }

    static void checkPlan(String destination, String startDate, int dayNum, int people, int rooms,
                          List<String> preferences, String checkIn, String checkOut) {
        text(destination);
        require(destination.length() <= 50 && dayNum >= 1 && dayNum <= 14 && people >= 1 && people <= 30
                && rooms >= 1 && rooms <= people);
        require(preferences.size() <= 12 && preferences.stream().allMatch(s -> !s.isBlank() && s.length() <= 32));
        LocalDate start = LocalDate.parse(startDate);
        LocalDate in = LocalDate.parse(checkIn);
        LocalDate out = LocalDate.parse(checkOut);
        require(!in.isBefore(start) && !out.isBefore(in) && out.isBefore(start.plusDays(dayNum)));
    }

    public record CreatePlan(String requestId, Form plan, boolean budgetConfirmed) {
        public CreatePlan {
            uuid(requestId);
            require(plan != null && budgetConfirmed);
        }
    }

    public record Decision(String requestId, String interactionId, int baseDraftVersion,
                           String optionId, boolean confirmed) {
        public Decision {
            uuid(requestId);
            uuid(interactionId);
            uuid(optionId);
            require(confirmed && baseDraftVersion > 0);
        }
    }

    public enum Status {
        QUEUED, RUNNING, WAITING_CHOICE, WAITING_FINAL, SAVING, RECONCILING, COMPLETED, FAILED, CANCELLED, EXPIRED
    }

    public enum Action { decide, cancel }

    public record Success<T>(@JsonProperty(required = true) int code, @JsonProperty(required = true) String message, T data) {
        public Success {
            require(code == 0 && data != null);
        }
    }

    public record Capabilities(boolean canCreate, boolean canResume, String currency, String scope,
                               long maxBudgetCents, int maxRevisions, String savePolicy) {
        public Capabilities {
            require("CNY".equals(currency) && "GROUP_TOTAL".equals(scope) && maxRevisions == 2
                    && maxBudgetCents >= 0 && maxBudgetCents <= 9_999_999_900L
                    && "AUTO_IF_COMPLETE_WITHIN_LIMIT_EXCEPT_REFRESH".equals(savePolicy));
        }
    }

    private static void task(String taskId, String eventSeq) {
        uuid(taskId);
        require(eventSeq != null && eventSeq.matches("0|[1-9][0-9]{0,18}"));
    }

    public record Created(String taskId, String workflowVersion, Status status, String eventSeq) {
        public Created {
            task(taskId, eventSeq);
            workflow(workflowVersion);
            require(status == Status.QUEUED);
        }
    }

    public record Accepted(String taskId, String operationId, int baseDraftVersion, Status status, String eventSeq) {
        public Accepted {
            task(taskId, eventSeq);
            uuid(operationId);
            require(status == Status.QUEUED && baseDraftVersion > 0);
        }
    }

    public record Cancelled(String taskId, Status status, String eventSeq) {
        public Cancelled {
            task(taskId, eventSeq);
            require(status == Status.CANCELLED);
        }
    }

    public record TaskSummary(String taskId, String destination, String updatedAt, Status status, String expiresAt) {
        public TaskSummary {
            uuid(taskId);
            text(destination);
            instant(updatedAt);
            require(status != null);
            if (expiresAt != null) instant(expiresAt);
        }
    }

    public record TaskList(List<TaskSummary> items, String nextCursor) {
        public TaskList {
            items = List.copyOf(items);
            if (nextCursor != null) text(nextCursor);
        }
    }

    public record Option(String optionId, @JsonProperty(required = true) Change change, long estimatedCents,
                         String description) {
        public Option {
            uuid(optionId);
            money(estimatedCents);
            text(description);
        }
    }

    public record Snapshot(String taskId, String workflowVersion, Status status, String stage, String eventSeq,
                           int draftVersion, int revisionCount, int maxRevisions, List<Action> actions,
                           @JsonProperty(required = true) String expiresAt,
                           @JsonProperty(required = true) String interactionId,
                           @JsonProperty(required = true) WaitReason reason,
                           @JsonProperty(required = true) RefreshDiff refresh,
                           @JsonProperty(required = true) Estimate estimate,
                           List<Option> options, @JsonProperty(required = true) String planId,
                           @JsonProperty(required = true) Integer version) {
        public Snapshot {
            task(taskId, eventSeq);
            workflow(workflowVersion);
            require(status != null && draftVersion >= 0 && revisionCount >= 0 && revisionCount <= 2
                    && maxRevisions == 2);
            if (!"Save".equals(stage)) Step.valueOf(stage);
            actions = List.copyOf(actions);
            options = List.copyOf(options);
            boolean waiting = status == Status.WAITING_CHOICE || status == Status.WAITING_FINAL;
            boolean complete = status == Status.COMPLETED;
            require((planId != null) == complete && (version != null) == complete);
            if (complete) {
                id(planId);
                require(version > 0);
            }
            if (waiting || complete || revisionCount > 0) require(draftVersion > revisionCount);
            if (waiting) {
                uuid(interactionId);
                instant(expiresAt);
                require("Budget".equals(stage) && actions.equals(List.of(Action.decide, Action.cancel))
                        && (status == Status.WAITING_CHOICE) == (reason == WaitReason.over_budget));
                checkWait(reason, estimate, revisionCount, options.stream().map(Option::change).toList(),
                        draftVersion, refresh);
                require(options.stream().map(Option::optionId).distinct().count() == options.size());
                for (Option option : options) {
                    long savings = option.change == null ? 0 : option.change.savingsCents();
                    require(option.estimatedCents == estimate.totalCents() - savings);
                }
            } else {
                require(interactionId == null && expiresAt == null && reason == null && refresh == null && estimate == null
                        && options.isEmpty());
                require(actions.equals(status == Status.QUEUED || status == Status.RUNNING
                        ? List.of(Action.cancel) : List.of()));
            }
        }
    }

    public record PlanEvent(String event, Snapshot data) {
        public PlanEvent {
            Status status = data.status;
            require(switch (event) {
                case "snapshot" -> true;
                case "progress" -> Set.of(Status.QUEUED, Status.RUNNING, Status.SAVING, Status.RECONCILING)
                        .contains(status);
                case "choice_required" -> status == Status.WAITING_CHOICE || status == Status.WAITING_FINAL;
                case "decision_accepted" -> status == Status.QUEUED;
                case "complete" -> status == Status.COMPLETED;
                case "failed" -> status == Status.FAILED;
                case "cancelled" -> status == Status.CANCELLED;
                case "expired" -> status == Status.EXPIRED;
                default -> false;
            });
        }
    }

    public enum FailureReason {
        unauthorized(401), not_allowed(403), not_found(404), request_conflict(409), stale_draft(409),
        stale_interaction(409), invalid_option(409), saving(409), active_task(409), expired(410),
        invalid_request(422), unavailable(503);

        public final int httpStatus;

        FailureReason(int httpStatus) {
            this.httpStatus = httpStatus;
        }
    }

    public record Failure(FailureReason reason, Status status) {}

    public record PlanError(int code, String message, Failure data) {
        public PlanError {
            text(message);
            require(data.reason.httpStatus == code && (code == 409 || data.status == null));
        }
    }
}
