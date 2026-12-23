package com.hope.chufala.config;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 天气查询使用 JDK SSE 传输，按请求建立连接。 */
@Configuration
public class McpConfig {
    @Bean
    public MapClientFactory mapClientFactory(@Value("${amap.api-key:}") String key) {
        return () -> {
            if (key.isBlank()) throw new IllegalStateException("未配置地图服务");
            var transport = HttpClientSseClientTransport.builder("https://mcp.amap.com")
                    .sseEndpoint("/sse?key=" + key).build();
            return McpClient.async(transport).requestTimeout(java.time.Duration.ofSeconds(5)).build();
        };
    }

    public interface MapClientFactory {
        McpAsyncClient create();
    }
}
