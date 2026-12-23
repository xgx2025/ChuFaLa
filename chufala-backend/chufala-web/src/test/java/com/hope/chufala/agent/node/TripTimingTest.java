package com.hope.chufala.agent.node;

import com.hope.chufala.model.dto.TripConstraints;
import com.hope.chufala.model.vo.AttractionInfoVO;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TripTimingTest {
    @Test
    void requireCompleteWindowIncludingTransitRestAndLunchClosure() {
        var a = new AttractionInfoVO();
        var b = new AttractionInfoVO();
        a.setName("A");
        b.setName("B");
        a.setId("1");
        b.setId("2");
        a.setPosition(new Double[]{120d,30d});
        b.setPosition(new Double[]{120.051,30d});
        a.setOpenTime("09:00-10:00");
        b.setOpenTime(a.getOpenTime());
        assertEquals(540, ItineraryAssembler.nextSlot(b.getOpenTime(), ItineraryAssembler.nextSlot(a.getOpenTime(),0)));
        var stops = List.of(a,b);
        assertThrows(PlanConstraintException.class, () -> TripTiming.project(stops, TripConstraints.DEFAULT, Map.of()));
        b.setOpenTime("09:00-11:30 13:00-18:00");
        b.setDescription("建议游玩 2 小时");
        TripTiming.project(stops, TripConstraints.DEFAULT, Map.of());
        assertEquals(30, a.getVisit().transitMinutes());
        assertEquals("13:00", b.getVisit().start());
        assertEquals("15:00", b.getVisit().end());
        assertThrows(PlanConstraintException.class, () -> TripTiming.project(stops, TripConstraints.DEFAULT, Map.of("2",660)));
    }
}
