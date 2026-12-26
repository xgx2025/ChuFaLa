package com.hope.chufala.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.node.ForecastService;
import com.hope.chufala.agent.tool.LiveEvidence;
import com.hope.chufala.agent.tool.LiveTravelTools;
import com.hope.chufala.agent.tool.QWeatherClient;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class QWeatherClientTest {
    private static final String HOST = "sample.xy.qweatherapi.com";
    private static final String LOOKUP = "https://" + HOST + "/geo/v2/city/lookup?location=%E5%BC%A0%E5%AE%B6%E7%95%8C&lang=zh";
    private static final String DAILY = "https://" + HOST + "/weather/v1/daily/29.13/110.48?days=7&localTime=true&lang=zh";
    private static final String GEO = """
            {"code":"200","location":[{"name":"张家界市","lat":"29.1250","lon":"110.479"}]}
            """;
    private static final String WEATHER = """
            {"metadata":{"attributions":["https://developer.qweather.com/attribution.html"]},"days":[
             {"forecastStartTime":"2030-04-02T00:00+08:00","daytime":{"condition":{"text":"晴"}},
              "temperatureMin":{"value":-1.25,"unit":"°C"},"temperatureMax":{"value":8,"unit":"°C"}},
             {"forecastStartTime":"2030-04-01T00:00+08:00","daytime":{"condition":{"text":"阴"}}}]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    @Test
    void jwtGzipLocalDatesCreditsAndReadOnlyRefresh(@TempDir Path dir) throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var file = Files.writeString(dir.resolve("test.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----");
        var weather = new ForecastService(new QWeatherClient(builder.build(), json, HOST, 7, "", "dev", "project",
                "kid", file.toString()), json);
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(WEATHER.getBytes(StandardCharsets.UTF_8));
        }
        server.expect(requestTo(LOOKUP)).andExpect(request -> {
            assertNull(request.getHeaders().getFirst("X-QW-Api-Key"));
            var parts = request.getHeaders().getFirst("Authorization").substring("Bearer ".length()).split("\\.");
            var decoder = Base64.getUrlDecoder();
            var header = json.readTree(decoder.decode(parts[0]));
            var payload = json.readTree(decoder.decode(parts[1]));
            assertEquals("EdDSA", header.path("alg").asText());
            assertEquals("kid", header.path("kid").asText());
            assertEquals("dev", payload.path("iss").asText());
            assertEquals("project", payload.path("sub").asText());
            assertTrue(payload.path("iat").isIntegralNumber());
            assertEquals(900, payload.path("exp").asLong() - payload.path("iat").asLong());
            try {
                var verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(pair.getPublic());
                verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
                assertTrue(verifier.verify(decoder.decode(parts[2])));
            } catch (java.security.GeneralSecurityException ex) { throw new AssertionError(ex); }
        }).andRespond(withSuccess(GEO, MediaType.APPLICATION_JSON));
        server.expect(requestTo(DAILY)).andExpect(headerDoesNotExist("X-QW-Api-Key"))
                .andExpect(header("Accept-Encoding", "gzip"))
                .andRespond(withSuccess(bytes.toByteArray(), MediaType.APPLICATION_JSON).header("Content-Encoding", "gzip"));
        var plan = new TravelItineraryVO();
        plan.setStartDate("2030-04-01");
        plan.setDestination("张家界");
        var one = new DailyScheduleVO();
        one.setDay(1);
        var two = new DailyScheduleVO();
        two.setDay(2);
        plan.setDailySchedules(List.of(one,two));
        var updates = weather.forTrip(plan);
        assertEquals(1, updates.size());
        assertNull(two.getWeather());
        assertEquals(2, updates.get(0).getDay());
        assertEquals("-1.3～8℃", updates.get(0).getTemperature());
        assertEquals("和风天气", updates.get(0).getWeatherSource());
        var tools = new LiveTravelTools(weather, null);
        assertTrue(tools.getCityForecast("张家界", new LiveEvidence("天气", false)).isEmpty());
        var evidence = new LiveEvidence("张家界2030-04-02天气", false);
        var result = tools.getCityForecast("张家界", evidence);
        evidence.observe("getCityForecast", json.writeValueAsString(result));
        assertEquals("晴", result.get(0).daytime());
        assertTrue(evidence.guard(Flux.just("晴")).blockLast().contains("和风天气 · https://developer.qweather.com/attribution.html"));
        server.verify();
    }

    @Test
    void apiKeyAndRateLimitDoNotCacheFailures() {
        var weather = new ForecastService(new QWeatherClient(builder.build(), json, HOST, 7, "fake", "", "", "", ""), json);
        server.expect(requestTo(LOOKUP)).andExpect(header("X-QW-Api-Key", "fake"))
                .andExpect(headerDoesNotExist("Authorization")).andRespond(withSuccess(GEO, MediaType.APPLICATION_JSON));
        server.expect(requestTo(DAILY)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(requestTo(DAILY)).andExpect(header("X-QW-Api-Key", "fake"))
                .andRespond(withSuccess(WEATHER, MediaType.APPLICATION_JSON));
        assertTrue(weather.forecasts("张家界").forecasts().isEmpty());
        assertEquals(1, weather.forecasts("张家界").forecasts().size());
        server.verify();
    }
}
