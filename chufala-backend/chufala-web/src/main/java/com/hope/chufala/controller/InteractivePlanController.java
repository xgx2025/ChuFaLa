package com.hope.chufala.controller;

import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.infra.budget.*;
import com.hope.chufala.model.dto.budget.BudgetContract;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.UUID;

import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;

/** 只接收登录用户的表单和显式决定。沿用独立契约，避免默认 JSON 转型、忽略额外字段。 */
@RestController
@ConditionalOnProperty(name = "ai.budget.admission-enabled", havingValue = "true")
@RequestMapping("/agent/interactive-plans")
@RequiredArgsConstructor
public class InteractivePlanController {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = BudgetContract.mapper();
    private final BudgetPolicy policy;
    private final PlanAdmission admission;
    private final PlanCommands commands;
    private final PlanQueries queries;
    private final BudgetEvents events;
    private final BudgetRunner runner;

    private long owner() {
        Claims claims = ThreadLocalUtils.get();
        Long user = claims == null ? null : claims.get("userId", Long.class);
        if (user == null || user <= 0) throw new PlanConflict(unauthorized);
        return user;
    }

    private static String identifier(String value) {
        try {
            if (value != null && UUID.fromString(value).toString().equals(value)) return value;
        } catch (IllegalArgumentException ignored) {
            // 统一协议错误
        }
        throw new PlanConflict(invalid_request);
    }

    private static <T> T parse(byte[] bytes, Class<T> type) {
        try {
            var data = JSON.readValue(bytes, type);
            if (data != null) return data;
        } catch (IOException ignored) {
            // 不向外暴露内部字段或异常
        }
        throw new PlanConflict(invalid_request);
    }

    private static <T> Success<T> ok(T data) { return new Success<>(0, "成功", data); }

    @GetMapping("/capabilities")
    public Success<Capabilities> capabilities() { return ok(policy.capabilities(owner())); }

    @PostMapping
    public ResponseEntity<Success<Created>> create(@RequestBody byte[] body,
            @RequestHeader(value = "X-Preference-Revision", required = false) String revision) {
        var user = owner();
        var request = parse(body, CreatePlan.class);
        var previous = commands.prior(user, request, revision);
        if (previous != null) return ResponseEntity.accepted().body(ok(previous));
        var cap = policy.capabilities(user);
        if (!cap.canCreate()) throw new PlanConflict(cap.canResume() ? not_allowed : unavailable);
        return ResponseEntity.accepted().body(ok(admission.create(user, request, revision)));
    }

    @GetMapping
    public Success<TaskList> list(@RequestParam(required = false) String createRequestId,
                                  @RequestParam(required = false) String cursor) {
        return ok(queries.list(owner(), createRequestId == null ? null : identifier(createRequestId), cursor, 20));
    }

    @GetMapping("/{task}")
    public Success<Snapshot> snapshot(@PathVariable String task) {
        return ok(queries.snapshot(owner(), identifier(task)));
    }

    @GetMapping("/{task}/events")
    public ResponseEntity<SseEmitter> subscribe(@PathVariable String task,
            @RequestHeader(value = "Last-Event-ID", required = false) String cursor) {
        var stream = events.open(owner(), identifier(task), cursor);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no").body(stream);
    }

    @PostMapping("/{task}/decisions")
    public ResponseEntity<Success<Accepted>> decide(@PathVariable String task, @RequestBody byte[] body) {
        var user = owner();
        var request = parse(body, Decision.class);
        var receipt = commands.decide(user, identifier(task), request, policy.capabilities(user).canResume());
        return ResponseEntity.accepted().body(ok(receipt));
    }

    @DeleteMapping("/{task}")
    public Success<Cancelled> cancel(@PathVariable String task,
            @RequestHeader(value = "Idempotency-Key", required = false) String request) {
        var receipt = commands.cancel(owner(), identifier(task), identifier(request));
        runner.stop(task);
        return ok(receipt);
    }

    private ResponseEntity<PlanError> error(FailureReason reason) {
        return ResponseEntity.status(reason.httpStatus).contentType(MediaType.APPLICATION_JSON).body(
                new PlanError(reason.httpStatus, reason.name(), new Failure(reason, null)));
    }

    @ExceptionHandler(PlanConflict.class)
    ResponseEntity<PlanError> conflict(PlanConflict failure) { return error(failure.reason); }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<PlanError> invalid() { return error(invalid_request); }

    @ExceptionHandler({DataAccessException.class, IllegalStateException.class})
    ResponseEntity<PlanError> offline() { return error(unavailable); }
}
