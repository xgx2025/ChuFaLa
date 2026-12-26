package com.hope.chufala.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 每个别名对应一个直连 Python 进程。仅在新批次选址，旧绑定不随地址池轮转。 */
@Component
public final class PythonEndpoints {
    public static final String HEADER = "X-AI-Owner";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient probe = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final Map<String, URI> hosts = new LinkedHashMap<>();
    private final List<String> aliases;
    private final AtomicInteger cursor = new AtomicInteger();
    private final String token;

    public record Binding(String alias, URI base, String boot) {
        public String key() { return alias + ":" + boot; }
    }

    public PythonEndpoints(@Value("${ai.internal.endpoints:${AI_INTERNAL_ENDPOINTS:}}") String config,
                           @Value("${ai.internal.token:}") String token) {
        this.token = token;
        if (!config.isBlank()) {
            for (String entry : config.split(",", -1)) {
                String[] pair = entry.trim().split("=", 2);
                if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9_-]{1,48}")) throw invalid();
                URI uri = URI.create(pair[1]);
                if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                        || uri.getFragment() != null || !uri.getPath().isEmpty()
                        || !List.of("http", "https").contains(uri.getScheme())
                        || hosts.containsValue(uri) || hosts.putIfAbsent(pair[0], uri) != null) throw invalid();
            }
            if (!token.matches("[!-~]+")) throw invalid();
        }
        aliases = List.copyOf(hosts.keySet());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请核对 AI_INTERNAL_ENDPOINTS 直连地址、别名和服务凭证");
    }

    public boolean enabled() { return !aliases.isEmpty(); }

    public Binding resolve(String key) throws IOException {
        if (key == null) throw new IOException("缺少执行归属");
        String[] pair = key.split(":", 2);
        URI uri = hosts.get(pair[0]);
        if (pair.length != 2 || uri == null || !pair[1].matches("[a-f0-9]{32}")) {
            throw new IOException("执行归属已失效");
        }
        return new Binding(pair[0], uri, pair[1]);
    }

    public Binding choose(String capability) throws IOException, InterruptedException {
        int start = cursor.getAndIncrement();
        long until = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        for (int offset = 0; offset < aliases.size(); offset++) {
            String alias = aliases.get(Math.floorMod(start + offset, aliases.size()));
            long left = until - System.nanoTime();
            if (left <= 0) break;
            var request = HttpRequest.newBuilder(hosts.get(alias).resolve("/internal/v1/capabilities"))
                    .timeout(Duration.ofNanos(Math.min(left, 1_000_000_000L)))
                    .header("Authorization", "Bearer " + token).GET().build();
            try {
                var response = probe.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) continue;
                var data = JSON.readTree(response.body());
                if (data == null || data.path("protocol").asInt() != 1 || !data.path("requireOwner").asBoolean()) continue;
                for (var supported : data.path("available")) {
                    if (capability.equals(supported.textValue())) return resolve(alias + ":" + data.path("boot").asText());
                }
            } catch (IOException ignored) {
                // 只对无副作用的能力探测尝试另一个地址。
            }
        }
        throw new IOException("没有可用的 Python 执行进程");
    }
}
