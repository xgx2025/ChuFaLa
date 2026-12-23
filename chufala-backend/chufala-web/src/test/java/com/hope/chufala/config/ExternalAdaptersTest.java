package com.hope.chufala.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.node.ForecastService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 仅在本地替身上验证天气和管理员嵌入适配，不连接任何外部渠道。 */
class ExternalAdaptersTest {
    @Test
    void noCredentialsLeaveForecastEmptyAndExperimentDisabled() {
        var json = new ObjectMapper();
        var client = new QWeatherConfig().qWeatherClient(json, "", 7, "", "", "", "", "");
        assertTrue(new ForecastService(client, json).forecasts("杭州").forecasts().isEmpty());
        assertThrows(IllegalStateException.class, () -> new VectorStoreConfig().dashscopeEmbeddingModel(""));
    }

    @Test
    void embeddingRequestUsesFixedModelAndChecksDimension() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var model = VectorStoreConfig.embeddingClient(builder, "fake");
        for (int size : List.of(1536, 2)) {
            String vector = "1,".repeat(size - 1) + "0";
            server.expect(requestTo("https://dashscope.aliyuncs.com/api/v1/services/embeddings/text-embedding/text-embedding"))
                    .andExpect(header("Authorization", "Bearer fake"))
                    .andExpect(jsonPath("$.model").value("text-embedding-v4"))
                    .andExpect(jsonPath("$.input.texts[0]").value("样例"))
                    .andExpect(jsonPath("$.parameters.dimension").value(1536))
                    .andRespond(withSuccess("""
                            {"output":{"embeddings":[{"embedding":[%s]}]}}
                            """.formatted(vector), MediaType.APPLICATION_JSON));
        }
        assertEquals(1536, model.embed("样例").length);
        assertThrows(IllegalStateException.class, () -> model.embed("样例"));
        server.verify();
    }
}
