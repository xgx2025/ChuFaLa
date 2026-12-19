package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlanItineraryNodeTest {
    @Test
    void missingModelTipsDoNotAbortRoutePlanning() {
        ChatClient chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        PlanProgressStreamManager progress = mock(PlanProgressStreamManager.class);
        PlanItineraryNode node = new PlanItineraryNode();
        ReflectionTestUtils.setField(node, "chatClient", chatClient);
        ReflectionTestUtils.setField(node, "planProgressStreamManager", progress);

        var modelResult = new PlanItineraryNode.PlanVo(List.of(
                new PlanItineraryNode.PlanVo.Schedule(List.of("1", "2", "3", "4"),
                        List.of("上午游览", "午后游览", "傍晚游览"))));
        when(chatClient.prompt().system(anyString()).user(anyString()).call()
                .responseEntity(PlanItineraryNode.PlanVo.class))
                .thenReturn(new ResponseEntity<>(null, modelResult));
        var candidates = IntStream.rangeClosed(1, 4).mapToObj(id -> {
            var a = new AttractionInfoVO();
            a.setId(String.valueOf(id));
            a.setName("景点" + id);
            a.setOpenTime("08:30-19:30");
            return a;
        }).toList();
        UserPlanDTO plan = new UserPlanDTO("杭州", 2, LocalDate.of(2026, 10, 20),
                1, List.of("美食"), 2000.0);
        TravelPlanState state = new TravelPlanState(Map.of(
                TravelPlanState.TASK_ID, "task-1", TravelPlanState.USER_PLAN, plan,
                TravelPlanState.CANDIDATE_ATTRACTIONS, candidates));

        Map<String, Object> result = node.apply(state);

        TravelItineraryVO itinerary = (TravelItineraryVO) result.get(TravelPlanState.ITINERARY_SKELETON);
        assertEquals(4, itinerary.getDailySchedules().get(0).getActivities().size());
        assertEquals("傍晚游览", itinerary.getDailySchedules().get(0).getActivities().get(2).getTip());
        assertEquals("", itinerary.getDailySchedules().get(0).getActivities().get(3).getTip());
        verify(progress).stageCompleted(eq("task-1"), eq("routes"), anyString(), anyString());
        plan.setDayNum(3);
        assertThrows(PlanConstraintException.class, () -> node.apply(state));
        plan.setDayNum(1);
        for (var invalid : List.of(List.of("5"), List.of("1", "1"), List.<String>of())) {
            modelResult.getSchedules().get(0).setAttractionIds(invalid);
            assertThrows(PlanConstraintException.class, () -> node.apply(state));
        }
        assertThrows(PlanConstraintException.class, () -> PlanItineraryNode.nextSlot("闭馆", 0));
        assertThrows(PlanConstraintException.class, () -> PlanItineraryNode.nextSlot("08:00-11:00", 800));
    }
}
