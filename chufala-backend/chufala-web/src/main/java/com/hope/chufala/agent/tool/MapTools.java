package com.hope.chufala.agent.tool;

import com.hope.chufala.config.McpConfig.MapClientFactory;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** 仅允许天气工具。初始化、查询和关闭均受本次请求约束。 */
@Component
@RequiredArgsConstructor
public class MapTools {
    private final MapClientFactory factory;

    public Mono<String> getWeather(String city) {
        return Mono.using(factory::create, client -> client.initialize().then(client.listTools())
                .flatMapIterable(McpSchema.ListToolsResult::tools)
                .map(McpSchema.Tool::name)
                .filter(name -> name.equals("maps_weather") || name.equals("mapsweather"))
                .next()
                .flatMap(name -> client.callTool(new McpSchema.CallToolRequest(name, Map.of("city", city))))
                .filter(result -> !Boolean.TRUE.equals(result.isError()))
                .flatMapIterable(McpSchema.CallToolResult::content)
                .ofType(McpSchema.TextContent.class)
                .map(McpSchema.TextContent::text)
                .next(), McpAsyncClient::close).timeout(Duration.ofSeconds(5));
    }
}
