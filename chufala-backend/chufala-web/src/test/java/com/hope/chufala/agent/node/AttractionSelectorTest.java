package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AttractionSelectorTest extends PlanningEntryFixture {
    private static final Path V1 = Path.of("../../chufala-ai/evaluations/v1");

    @Test
    void defaultEntryNeedsNoPython() throws Exception {
        replay("hangzhou", null);
    }

    @Test
    void sharedRequestOmitsImagesAndPreservesCalendarDatesAndCents() throws Exception {
        var plan = json.treeToValue(read("request"), UserPlanDTO.class);
        var candidates = List.of(json.treeToValue(read("candidates").get("attractions"), AttractionInfoVO[].class));
        candidates.get(0).setImage("https://example.invalid/private");
        var request = PythonAttractionSelector.request("hangzhou", plan, candidates);
        assertEquals(json.readTree(Files.readString(V1.resolve("request.json"))), json.readTree(json.writeValueAsBytes(request)));
        plan.setBudget(100.005);
        candidates.get(0).setPrice(null);
        candidates.get(1).setPrice(1.005);
        var fractional = PythonAttractionSelector.request("hangzhou", plan, candidates);
        assertEquals(10001L, fractional.budgetCents());
        assertNull(fractional.candidates().get(0).priceCents());
        assertEquals(101L, fractional.candidates().get(1).priceCents());
    }

    @Test
    void rejectWrongTaskModelOrNumericIdBeforeBusinessValidation() throws Exception {
        byte[] data = Files.readAllBytes(V1.resolve("response.json"));
        var response = PythonAttractionSelector.decode("hangzhou", data);
        assertEquals(123, response.usage().inputTokens());
        assertEquals(45, response.usage().outputTokens());
        assertEquals("11", response.schedules().get(0).getAttractionIds().get(0));
        assertThrows(IOException.class, () -> PythonAttractionSelector.decode("other", data));
        var changed = (ObjectNode) json.readTree(data);
        changed.put("model", "other");
        assertThrows(IOException.class, () -> PythonAttractionSelector.decode("hangzhou", json.writeValueAsBytes(changed)));
        var first = (ObjectNode) json.readTree(data);
        ((ObjectNode) first.at("/schedules/0")).putArray("attractionIds").add(11);
        assertThrows(IOException.class, () -> PythonAttractionSelector.decode("hangzhou", json.writeValueAsBytes(first)));
        assertThrows(IllegalArgumentException.class, () -> new PythonAttractionSelector("http://localhost", ""));
    }
}
