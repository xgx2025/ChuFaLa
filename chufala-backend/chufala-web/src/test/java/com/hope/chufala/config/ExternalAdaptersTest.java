package com.hope.chufala.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.node.ForecastService;
import com.hope.chufala.agent.tool.MapTools;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 仅在本地替身上验证天气和管理员嵌入适配，不连接任何外部渠道。 */
class ExternalAdaptersTest {
    @Test
    void weatherOnlyAndCloseAfterQuery() {
        var client = mock(McpAsyncClient.class);
        var other = mock(McpSchema.Tool.class);
        when(other.name()).thenReturn("maps_search");
        var weather = mock(McpSchema.Tool.class);
        when(weather.name()).thenReturn("maps_weather");
        when(client.initialize()).thenReturn(Mono.empty());
        when(client.listTools()).thenReturn(Mono.just(new McpSchema.ListToolsResult(List.of(other, weather), null)));
        when(client.callTool(any())).thenReturn(Mono.just(new McpSchema.CallToolResult("预报", false)));
        assertEquals("预报", new MapTools(() -> client).getWeather("杭州").block());
        verify(client).callTool(argThat(request -> request.name().equals("maps_weather")
                && "杭州".equals(request.arguments().get("city"))));
        verify(client).close();
    }

    @Test
    void noCredentialsLeaveForecastEmptyAndExperimentDisabled() {
        var maps = new MapTools(new McpConfig().mapClientFactory(""));
        assertTrue(new ForecastService(maps, new ObjectMapper()).forecasts("杭州").isEmpty());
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
