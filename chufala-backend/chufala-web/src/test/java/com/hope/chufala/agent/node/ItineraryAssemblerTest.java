package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ItineraryAssemblerTest {
    @Test
    void missingModelTipsDoNotAbortRoutePlanning() {
        var modelResult = new ItineraryAssembler.PlanVo(List.of(
                new ItineraryAssembler.PlanVo.Schedule(List.of("1", "2", "3", "4"),
                        List.of("上午游览", "午后游览", "傍晚游览"))));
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

        Map<String, Object> result = ItineraryAssembler.assemble(state, modelResult);

        TravelItineraryVO itinerary = (TravelItineraryVO) result.get(TravelPlanState.ITINERARY_SKELETON);
        assertEquals(4, itinerary.getDailySchedules().get(0).getActivities().size());
        assertEquals("傍晚游览", itinerary.getDailySchedules().get(0).getActivities().get(2).getTip());
        assertEquals("", itinerary.getDailySchedules().get(0).getActivities().get(3).getTip());
        plan.setDayNum(3);
        assertThrows(PlanConstraintException.class, () -> ItineraryAssembler.assemble(state, modelResult));
        plan.setDayNum(1);
        for (var invalid : List.of(List.of("5"), List.of("1", "1"), List.<String>of())) {
            modelResult.getSchedules().get(0).setAttractionIds(invalid);
            assertThrows(PlanConstraintException.class, () -> ItineraryAssembler.assemble(state, modelResult));
        }
        assertThrows(PlanConstraintException.class, () -> ItineraryAssembler.nextSlot("闭馆", 0));
        assertThrows(PlanConstraintException.class, () -> ItineraryAssembler.nextSlot("08:00-11:00", 800));
    }
}
