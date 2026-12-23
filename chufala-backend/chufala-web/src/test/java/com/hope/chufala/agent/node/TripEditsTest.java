package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.node.TripEdits.Edit;
import com.hope.chufala.agent.node.TripEdits.Stop;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.dto.TripConstraints;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IPlanHistoryService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TripEditsTest {
    private final PlanHistoryMapper mapper = mock(PlanHistoryMapper.class);
    private final IPlanHistoryService history = mock(IPlanHistoryService.class);
    private final IAttractionService places = mock(IAttractionService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final TripEdits service = new TripEdits(history, mapper, places, json);
    private final Stop park = new Stop("1", 60);
    private final Stop gallery = new Stop("2", 75);
    private final Stop museum = new Stop("3", 90);

    @BeforeEach
    void setup() throws Exception {
        String saved = """
            {"planId":"42","version":1,"people":2,"startDate":"2030-04-01","dayNum":2,"budget":50,
             "roomCount":1,"checkIn":"2030-04-01","checkOut":"2030-04-01","destination":"杭州",
             "budgetSummary":{"breakdown":[]},"planning":{"workflow":"python-v2","constraints":{"mustVisit":["公园"]}},
             "dailySchedules":[{"day":1,"activities":[{"id":"1","visit":{"start":"09:00","minutes":60}}]},
                               {"day":2,"activities":[{"id":"2","visit":{"start":"09:00","minutes":75}}]}]}
            """;
        when(history.queryPlanResult(42L, 7L)).thenAnswer(i -> json.readValue(saved, TravelItineraryVO.class));
        var options = json.readValue("""
            [{"id":"1","name":"公园","openTime":"全天","price":0},
             {"id":"2","name":"画廊","openTime":"09:00-10:30","price":40},
             {"id":"3","name":"博物馆","openTime":"全天"}]
            """, AttractionInfoVO[].class);
        when(places.queryAttractionByCity("杭州")).thenReturn(List.of(options));
        when(mapper.lockPlan(42, 7)).thenReturn(42L);
        when(mapper.editedVersion(eq(42L), anyString())).thenReturn(null);
    }

    private Edit edit(Stop first, Stop... next) {
        return new Edit(1, List.of("1"), List.of(List.of(first), List.of(next)), null, null, false);
    }

    @Test
    void rejectsConflictingCombinationsBeforeWriting() {
        assertThrows(IllegalArgumentException.class, () -> service.preview(7, 42, edit(park, park)));
        assertThrows(IllegalArgumentException.class, () -> service.preview(7, 42, edit(museum, park)));
        assertThrows(IllegalArgumentException.class, () -> service.preview(7, 42, edit(new Stop("1", 61), gallery)));
        assertThrows(IllegalArgumentException.class, () -> service.preview(7, 42, edit(park, new Stop("99", 10))));
        assertThrows(PlanConstraintException.class, () -> service.preview(7, 42, edit(park, museum, gallery)));
        assertThrows(IllegalArgumentException.class, () -> service.preview(7, 42,
                new Edit(1, List.of(), List.of(List.of(museum), List.of(gallery)), null, null, false)));
        verifyNoInteractions(mapper);
    }

    @Test
    void checksPreviewAgainAndUsesOneVersionForRetries() {
        var input = edit(park, gallery, museum);
        var preview = service.preview(7, 42, input);
        var budget = preview.plan().getBudgetSummary();
        assertEquals(80.0, budget.getTotal());
        assertEquals(30.0, budget.getOverBudget().doubleValue());
        assertTrue(budget.getMissing().contains("第2天门票 博物馆"));
        assertEquals("10:15", preview.plan().getDailySchedules().get(1).getActivities().get(0).getVisit().end());
        verifyNoInteractions(mapper);
        assertThrows(IllegalArgumentException.class, () -> service.confirm(7, 42, input));
        var changed = new Edit(1, input.lockedIds(), edit(park, gallery).days(), preview.requestId(), preview.fingerprint(), true);
        assertThrows(TripAdjustments.Conflict.class, () -> service.confirm(7, 42, changed));
        var decision = new Edit(1, input.lockedIds(), input.days(), preview.requestId(), preview.fingerprint(), true);
        var result = service.confirm(7, 42, decision);
        assertEquals(2, result.getVersion());
        when(mapper.editedVersion(42, preview.requestId())).thenReturn(2);
        when(history.queryVersion(42L, 7L, 2)).thenReturn(result);
        var later = new TravelItineraryVO();
        later.setVersion(3);
        when(history.queryPlanResult(42L, 7L)).thenReturn(later);
        assertEquals(2, service.confirm(7, 42, decision).getVersion());
        verify(mapper).append(eq(42L), eq(2), eq(preview.requestId()), eq("edit"), eq(1), anyString());
        assertThrows(TripAdjustments.Conflict.class, () -> service.preview(7, 42, input));
    }

    @Test
    void firstDayProposalUsesSelectedRouteAndDoesNotWriteAVersion() throws Exception {
        var python = mock(PythonPlanClient.class);
        var adjustments = new TripAdjustments(history, mapper, places, python, json);
        var selection = new TripAdjustments.Selection("42", 1, List.of("2"));
        var trip = history.queryPlanResult(42L, 7L);
        var first = trip.getDailySchedules().get(0).getActivities().get(0);
        first.setName("湖畔步道");
        first.setOpenTime("全天");
        when(history.queryPlanResult(42L, 7L)).thenReturn(trip);
        assertThrows(PlanConstraintException.class, () -> adjustments.propose(7, 81, selection, 3));
        verifyNoInteractions(python);
        when(python.propose(any())).thenReturn(new PythonPlanClient.Proposal(
                "42", 1, 1, "rain-morning-outdoor", List.of("3"), "ready"));
        var card = adjustments.propose(7, 81, selection, 1);
        verify(python).propose(argThat(c -> c.day() == 1 && c.route().get(0).id().equals("1")));
        assertEquals(1, card.diff().day());
        assertEquals("1", card.diff().before().stops().get(0).id());
        assertEquals("3", card.diff().after().stops().get(0).id());
        assertEquals("2", trip.getDailySchedules().get(1).getActivities().get(0).getId());
        verify(mapper, never()).append(anyLong(), anyInt(), anyString(), anyString(), anyInt(), anyString());
    }
}
