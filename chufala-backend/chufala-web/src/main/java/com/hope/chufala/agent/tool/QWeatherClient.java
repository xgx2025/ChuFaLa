package com.hope.chufala.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

/** 用 GeoAPI 解析目的地，再查询目的地当地时间的逐日预报。 */
@RequiredArgsConstructor
public class QWeatherClient {
    private final RestClient http;
    private final ObjectMapper json;
    private final String host;
    private final int days;
    private final String apiKey;
    private final String developerId;
    private final String projectId;
    private final String keyId;
    private final String privateKeyPath;
    private final Cache<String, String> coordinates = Caffeine.newBuilder()
            .maximumSize(1024).expireAfterWrite(Duration.ofHours(24)).build();

    public String getWeather(String city) throws Exception {
        if (!host.matches("(?i)(?:[a-z0-9-]+\\.)+qweatherapi\\.com")) {
            throw new ConfigurationFailure("HOST");
        }
        if (days < 1 || days > 30) throw new ConfigurationFailure("DAYS");
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ACCEPT_ENCODING, "gzip");
        if (!apiKey.isBlank()) {
            if (!keyId.isBlank() || !privateKeyPath.isBlank()) throw new ConfigurationFailure("MULTIPLE_AUTH");
            headers.set("X-QW-Api-Key", apiKey);
        } else {
            headers.setBearerAuth(token());
        }
        String position = coordinates.getIfPresent(city);
        if (position == null) {
            String response = get("/geo/v2/city/lookup?location={city}&lang=zh", headers, city);
            JsonNode geo = json.readTree(response);
            if (!"200".equals(geo.path("code").asText())) throw new ConfigurationFailure("CITY_LOOKUP");
            for (JsonNode place : geo.path("location")) {
                if (!name(city).equalsIgnoreCase(name(place.path("name").asText()))) continue;
                position = coordinate(place, "lat", 90) + "/" + coordinate(place, "lon", 180);
                coordinates.put(city, position);
                break;
            }
            if (position == null) throw new ConfigurationFailure("CITY_NOT_FOUND");
        }
        return get("/weather/v1/daily/" + position + "?days=" + days + "&localTime=true&lang=zh", headers);
    }

    /** 仅允许固定的故障类型进入日志。 */
    public static final class ConfigurationFailure extends RuntimeException {
        private ConfigurationFailure(String reason) { super(reason); }
    }

    private static String name(String city) {
        return city.length() > 2 && city.endsWith("市") ? city.substring(0, city.length() - 1) : city;
    }

    private static String coordinate(JsonNode place, String field, int max) {
        BigDecimal value = new BigDecimal(place.path(field).asText());
        if (value.abs().compareTo(BigDecimal.valueOf(max)) > 0) throw new ConfigurationFailure("COORDINATE");
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private String get(String path, HttpHeaders headers, Object... args) throws IOException {
        var response = http.get().uri("https://" + host + path, args)
                .headers(h -> h.addAll(headers)).retrieve().toEntity(byte[].class);
        byte[] bytes = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful() || bytes == null) throw new IOException("EMPTY");
        if ("gzip".equalsIgnoreCase(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING))) {
            try (var input = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                bytes = input.readNBytes(1_048_577);
            }
        }
        if (bytes.length > 1_048_576) throw new IOException("SIZE");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private String token() throws Exception {
        if (developerId.isBlank() || projectId.isBlank() || keyId.isBlank() || privateKeyPath.isBlank()) {
            throw new ConfigurationFailure("CREDENTIALS");
        }
        String pem = Files.readString(Path.of(privateKeyPath)).replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
        var key = KeyFactory.getInstance("Ed25519").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        long issued = Instant.now().getEpochSecond() - 30;
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString(json.writeValueAsBytes(Map.of("alg", "EdDSA", "kid", keyId)));
        String body = encoder.encodeToString(json.writeValueAsBytes(Map.of("iss", developerId, "sub", projectId,
                "iat", issued, "exp", issued + 900)));
        String input = header + "." + body;
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(key);
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + encoder.encodeToString(signature.sign());
    }
}
