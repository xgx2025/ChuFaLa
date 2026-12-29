package com.hope.chufala.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.model.vo.ChatProgress.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 公开的结果标签只能来自当前查询允许展示的字段。 */
class ChatStepDetailsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void labelsExcludePrivateFieldsAndUntrustedValues() throws Exception {
        var args = json.readTree("""
                {"city":"杭州","keyword":"secret"}
                """);
        var data = json.readTree("""
                [{"name":"湖畔酒店","phone":"secret"},{"name":"湖畔酒店"},{"name":"<script>"},{"name":"https://invalid"}]
                """);
        var hotels = ChatStepDetails.tool(Kind.HOTELS, args, data);
        assertEquals("杭州", hotels.subject());
        assertEquals(List.of("湖畔酒店"), hotels.items());
        for (var kind : List.of(Kind.ORDERS, Kind.PROFILE, Kind.QUOTE)) {
            assertNull(ChatStepDetails.tool(kind, args, data));
        }
        var rooms = ChatStepDetails.tool(Kind.ROOMS, args, json.readTree("""
                {"name":"湖畔酒店","rooms":[{"id":"secret","name":"湖景双床房","priceCents":12345}]}
                """));
        assertEquals("湖畔酒店", rooms.subject());
        assertEquals(List.of("湖景双床房"), rooms.items());
        assertEquals(List.of("查询时可订 0 间"), ChatStepDetails.tool(Kind.ROOMS, args,
                json.readTree("{\"availableRooms\":0}")).items());
        assertEquals(List.of("2030-02-03 08:12:00"), ChatStepDetails.tool(Kind.CLOCK, args,
                json.readTree("\"2030-02-03T08:12\"")).items());
        assertNull(ChatStepDetails.tool(Kind.CLOCK, args, data));
        assertNull(ChatStepDetails.tool(Kind.WEATHER, args, data));
    }
}
