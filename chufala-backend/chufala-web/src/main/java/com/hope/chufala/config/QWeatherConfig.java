package com.hope.chufala.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.tool.QWeatherClient;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** 和风天气使用独立 HTTPS 客户端，禁止携带认证头跟随跳转。 */
@Configuration
public class QWeatherConfig {
    @Bean
    public QWeatherClient qWeatherClient(ObjectMapper json,
            @Value("${qweather.host:}") String host,
            @Value("${qweather.days:7}") int days,
            @Value("${qweather.api-key:}") String apiKey,
            @Value("${qweather.developer-id:}") String developerId,
            @Value("${qweather.project-id:}") String projectId,
            @Value("${qweather.key-id:}") String keyId,
            @Value("${qweather.private-key-path:}") String privateKeyPath) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(4));
        return new QWeatherClient(RestClient.builder().requestFactory(factory).build(), json, host, days,
                apiKey, developerId, projectId, keyId, privateKeyPath);
    }
}
