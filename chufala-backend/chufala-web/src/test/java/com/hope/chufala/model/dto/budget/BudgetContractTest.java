package com.hope.chufala.model.dto.budget;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

class BudgetContractTest {
    private static final JsonMapper JSON = BudgetContract.mapper();
    private static final ObjectNode SAMPLES = load("public").deepCopy();
    static {
        load("internal").fields().forEachRemaining(entry -> {
            assertFalse(SAMPLES.has(entry.getKey()));
            SAMPLES.set(entry.getKey(), entry.getValue());
        });
    }

    private static JsonNode load(String name) {
        try (var input = BudgetContractTest.class.getResourceAsStream("/budget/contract/" + name + ".json")) {
            return JSON.readTree(Objects.requireNonNull(input));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static JavaType type(String model) {
        Class<?> result = switch (model) {
            case "CapabilitiesResult" -> Capabilities.class;
            case "CreatedResult" -> Created.class;
            case "AcceptedResult" -> Accepted.class;
            case "CancelledResult" -> Cancelled.class;
            case "ListResult" -> TaskList.class;
            case "SnapshotResult" -> Snapshot.class;
            default -> null;
        };
        if (result != null) return JSON.getTypeFactory().constructParametricType(Success.class, result);
        for (var group : List.of(InteractivePlan.class, BudgetProtocol.class)) {
            for (var nested : group.getDeclaredClasses()) {
                if (nested.getSimpleName().equals(model)) return JSON.constructType(nested);
            }
        }
        throw new AssertionError(model);
    }

    private static Object decode(JsonNode sample) throws JsonProcessingException {
        return JSON.readValue(sample.required("body").toString(), type(sample.required("model").asText()));
    }

    @TestFactory
    List<DynamicTest> validWireDocuments() {
        List<DynamicTest> tests = new ArrayList<>();
        SAMPLES.fields().forEachRemaining(entry -> tests.add(DynamicTest.dynamicTest(entry.getKey(), () -> {
            var sample = entry.getValue();
            var decoded = decode(sample);
            assertNotNull(decoded);
            if (decoded instanceof CreatePlan create) {
                assertEquals("zero".equals(entry.getKey()) ? 0 : 100000, create.plan().budgetCents());
            }
            if (decoded instanceof OperationResult || decoded instanceof Decision || decoded instanceof Success<?>) {
                assertEquals(sample.get("body"), JSON.readTree(JSON.writeValueAsBytes(decoded)));
            }
        })));
        return tests;
    }

    @TestFactory
    List<DynamicTest> malformedWireDocuments() {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode item : load("invalid")) {
            String name = item.required("sample").asText();
            String path = item.required("path").asText();
            tests.add(DynamicTest.dynamicTest(name + "." + path, () -> {
                JsonNode sample = SAMPLES.required(name).deepCopy();
                String[] keys = path.split("\\.");
                JsonNode parent = sample.required("body");
                for (int i = 0; i < keys.length - 1; i++) {
                    parent = parent.isArray() ? parent.required(Integer.parseInt(keys[i])) : parent.required(keys[i]);
                }
                String key = keys[keys.length - 1];
                if (parent instanceof ArrayNode array) array.set(Integer.parseInt(key), item.get("value"));
                else if (item.has("value")) ((ObjectNode) parent).set(key, item.get("value"));
                else assertNotNull(((ObjectNode) parent).remove(key));
                assertThrows(JsonProcessingException.class, () -> decode(sample));
            }));
        }
        return tests;
    }

    @Test
    void canonicalWireVectors() throws Exception {
        var start = (StartRequest) decode(SAMPLES.get("start"));
        var first = BudgetIdentity.start(start.operation(), 1, start.graph(), start.snapshot());
        assertEquals(start.operation(), first.operation());
        assertEquals("4dbd50b8faf9070ba5b24cbcb987d0da8ed1c28af04efde521cf36182cefe868", first.operation().inputDigest());
        ObjectNode legacy = JSON.valueToTree(first);
        legacy.remove("deadlineEpochMs");
        var operation = (ObjectNode) legacy.required("operation");
        operation.remove(List.of("epoch", "operationId", "inputDigest"));
        operation.put("graphRevision", "budget-pilot-1");
        assertEquals("64cb4b698144b1fbdb02ce13fe53753f844e08c568f808bd3873594b2a8d9d1b", BudgetIdentity.digest(legacy));
        var numbers = JSON.createObjectNode();
        numbers.putArray("😀").add("杭州").add(1.0).add(-0.0).add(0.0001).add(1e-5).add(1e15)
                .add(1e16).add(1e23).add(Double.MIN_VALUE);
        numbers.put("\ue000", "x");
        assertEquals("982e4ec627e365f25271da599b9f6a1d7e2716963e1c82ed6009ca48db060736", BudgetIdentity.digest(numbers));
        var step = (StepRequest) decode(SAMPLES.get("step"));
        assertEquals(step, BudgetIdentity.step(step.operation(), step.deadlineEpochMs(), step.plan(), step.state()));
        for (String key : List.of("resume", "refresh", "reprice", "priceChoice")) {
            var r = (ResumeRequest) decode(SAMPLES.get(key));
            assertEquals(r, BudgetIdentity.resume(r.operation(), r.deadlineEpochMs(), r.graph(), r.command()), key);
        }
        for (String key : List.of("interrupt", "reissued", "priceWait")) {
            var result = (OperationResult) decode(SAMPLES.get(key));
            var wait = (Interrupted) result.outcome();
            var snapshot = key.equals("priceWait")
                    ? ((Refresh) ((ResumeRequest) decode(SAMPLES.get("reprice"))).command()).snapshot()
                    : first.snapshot();
            String digest = BudgetIdentity.evidence(snapshot);
            assertEquals(wait.draft().draftDigest(), digest);
            for (var p : wait.options()) {
                assertEquals(p.previewDigest(), BudgetIdentity.preview(result.operation(), result.graph(), digest, p.change()));
            }
        }
    }

    @Test
    void exportTypedMessagesForPythonReadback() throws IOException {
        var messages = JSON.createObjectNode();
        for (var entries = SAMPLES.fields(); entries.hasNext();) {
            var entry = entries.next();
            messages.set(entry.getKey(), JSON.valueToTree(decode(entry.getValue())));
        }
        var dir = Files.createDirectories(Path.of("target", "budget-contract"));
        JSON.writeValue(dir.resolve("java.json").toFile(), messages);
    }

    @Test
    void validRequestsCanConflictWithTrustedContext() throws Exception {
        // Synthetic preconditions only. No controller, DB, transaction, or identity lookup.
        var waiting = JSON.treeToValue(SAMPLES.at("/waiting/body/data"), Snapshot.class);
        for (var item : load("conflicts")) {
            var context = item.required("context");
            var request = decode(SAMPLES.required(item.required("sample").asText()));
            if (request instanceof Decision d) {
                var error = JSON.treeToValue(item.required("expected"), PlanError.class);
                FailureReason reason;
                if (context.has("owner")) {
                    assertNotEquals(context.get("principal"), context.get("owner"));
                    assertNull(error.data().status());
                    reason = FailureReason.not_found;
                } else if (context.has("now")) {
                    assertFalse(Instant.parse(context.get("now").asText()).isBefore(Instant.parse(waiting.expiresAt())));
                    reason = FailureReason.expired;
                } else if (context.has("previous")) {
                    var previous = JSON.treeToValue(context.get("previous"), Decision.class);
                    assertEquals(previous.requestId(), d.requestId());
                    assertNotEquals(previous, d);
                    reason = FailureReason.request_conflict;
                } else if (context.has("currentDraft")) {
                    assertNotEquals(context.get("currentDraft").asInt(), d.baseDraftVersion());
                    reason = FailureReason.stale_draft;
                } else if (context.has("currentInteraction")) {
                    assertNotEquals(context.get("currentInteraction").asText(), d.interactionId());
                    reason = FailureReason.stale_interaction;
                } else {
                    for (var allowed : context.required("allowed")) assertNotEquals(allowed.asText(), d.optionId());
                    reason = FailureReason.invalid_option;
                }
                assertEquals(reason, error.data().reason());
                assertEquals(reason.httpStatus, error.code());
            } else {
                var error = JSON.treeToValue(item.required("expected"), BudgetProtocol.InternalError.class);
                assertEquals(409, error.error().httpStatus);
                if (context.has("checkpointId")) {
                    assertNotEquals(((ResumeRequest) request).graph().expectedCheckpointId(),
                            context.get("checkpointId").asText());
                    assertEquals(ErrorCode.stale_parent, error.error());
                } else if (context.has("boot")) {
                    assertInstanceOf(StopRequest.class, request);
                    assertNotEquals(SAMPLES.at("/graphCapabilities/body/boot"), context.get("boot"));
                    assertEquals(ErrorCode.wrong_owner, error.error());
                } else {
                    assertTrue(context.required("inFlight").asBoolean());
                    assertEquals(ErrorCode.in_flight, error.error());
                }
            }
        }
    }
}
