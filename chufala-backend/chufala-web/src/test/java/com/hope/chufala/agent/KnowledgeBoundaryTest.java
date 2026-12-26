package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.LiveEvidence;
import com.hope.chufala.config.VectorStoreConfig;
import com.hope.chufala.controller.dev.RAGController;
import com.hope.chufala.security.AccessControl;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class KnowledgeBoundaryTest {
    @Test
    void weatherRequiresTheRequestedCityAndDay() {
        var day = java.time.LocalDate.of(2030, 4, 1);
        var evidence = new LiveEvidence("杭州明天会下雨吗？", false);
        assertFalse(evidence.acceptsForecast("苏州", "2030-04-02", day));
        assertFalse(evidence.acceptsForecast("杭州", "2030-04-01", day));
        assertTrue(evidence.acceptsForecast("杭州市", "2030-04-02", day));
        assertFalse(new LiveEvidence("天气怎么样？", false).acceptsForecast("苏州", "2030-04-01", day));
        assertTrue(new LiveEvidence("天气怎么样？", false, true).acceptsForecast("苏州", "2030-04-01", day));
        var dated = new LiveEvidence("苏州四月一日天气", false);
        assertFalse(dated.acceptsForecast("杭州", "2030-04-01", day));
        assertFalse(dated.acceptsForecast("苏州", "2030-04-02", day));
        assertTrue(dated.acceptsForecast("苏州", "2030-04-01", day));
        assertTrue(new LiveEvidence("杭州十二月三十一号的天气", false).acceptsForecast("杭州", "2030-12-31", day));
        assertTrue(new LiveEvidence("杭州未来三天天气", false)
                .acceptsForecast("杭州", "2030-04-03", day));
    }
    @Test
    void labDoesNotRequireMilvusOrEmbeddingProviderAtStartup() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AccessControl.class, () -> mock(AccessControl.class));
            context.register(VectorStoreConfig.class, RAGController.class);
            context.refresh();
            assertNotNull(context.getBean(RAGController.class));
            assertFalse(context.getBeanFactory().containsSingleton("milvusClient"));
            assertFalse(context.getBeanFactory().containsSingleton("vectorStore"));
        }
    }

    @Test
    void emptyAndUnrelatedResultsCannotAuthorizeLiveClaims() {
        var evidence = new LiveEvidence("最新天气、房价和库存", true);
        evidence.observe("getCityForecast", "[]");
        evidence.observe("getRoomAvailability", "null");
        evidence.observe("findHotelByAttraction", "[{\"priceCents\":23000}]");
        assertTrue(evidence.guard(Flux.just("虚构")).blockLast().contains("无法核实"));
        evidence.observe("getRoomAvailability", "{\"availableRooms\":0}");
        assertTrue(evidence.guard(Flux.just("虚构")).blockLast().contains("无法核实"));
        evidence.observe("getCityForecast", "[{\"daytime\":\"晴\"}]");
        assertEquals("已查询", evidence.guard(Flux.just("已查询")).blockLast());
        assertEquals("原预报", new LiveEvidence("旧行程天气", true).guard(Flux.just("原预报")).blockLast());
    }
}
