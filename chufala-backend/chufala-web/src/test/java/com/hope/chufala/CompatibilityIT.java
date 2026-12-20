package com.hope.chufala;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.security.JwtTokenService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import static org.junit.jupiter.api.Assertions.*;

/** 显式执行。要求独占的回环 MySQL、Redis 和含迁移基线的 Git 历史。 */
class CompatibilityIT {
    private static final String BASE = "9d263613bd78b306fb5b1cff01a77a81423344af";
    private static final Path DB = Path.of("../db");
    private final String mysql = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT")) + "/";
    private final int redis = Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT"));
    private final String password = System.getenv("CHUFALA_TEST_MYSQL_PASSWORD");
    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String upgraded = "m6_upgrade_" + suffix;
    private final String fresh = "m6_fresh_" + suffix;
    private final JdbcTemplate admin = database("");
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private String origin;
    private JwtTokenService tokens;

    private JdbcTemplate database(String name) {
        return new JdbcTemplate(new DriverManagerDataSource(mysql + name, "root", password));
    }

    @Test
    void upgradeAndUseOriginalHttpEndpointsWithoutPython() throws Exception {
        var baseline = new ProcessBuilder("git", "show", BASE + ":chufala-backend/db/chufala_db.sql").start();
        String schema = new String(baseline.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, baseline.waitFor(), "请先准备包含 9d26361 的 Git 历史");
        admin.execute("CREATE DATABASE " + fresh);
        try {
            admin.execute("CREATE DATABASE " + upgraded);
            try {
                apply(fresh, Files.readString(DB.resolve("chufala_db.sql")));
                apply(upgraded, schema);
                var sql = database(upgraded);
                seed(sql);
                for (String step : List.of("chat", "trip", "preference")) {
                    apply(upgraded, Files.readString(DB.resolve("migration/20261220_" + step + ".sql")));
                }
                compareSchemas();
                assertEquals(1, sql.queryForObject("SELECT count(*) FROM hotel_booking_request WHERE message_id IS NULL", Integer.class));
                assertEquals(0, sql.queryForObject("SELECT count(*) FROM travel_preference", Integer.class));
                try (var app = start()) {
                    origin = "http://127.0.0.1:" + app.getWebServer().getPort();
                    tokens = app.getBean(JwtTokenService.class);
                    verifyHistory();
                    verifyBooking(sql);
                }
            } finally {
                admin.execute("DROP DATABASE " + upgraded);
            }
        } finally {
            admin.execute("DROP DATABASE " + fresh);
        }
    }

    private void apply(String name, String script) throws Exception {
        // MySQL 客户端的 delimiter 指令不属于 JDBC 语法。保留触发器正文内部的分号。
        try (var connection = database(name).getDataSource().getConnection()) {
            var parts = script.replace("\r", "").split("(?m)^delimiter ;;?\\n");
            for (int i = 0; i < parts.length; i++) {
                var source = new ByteArrayResource(parts[i].getBytes(StandardCharsets.UTF_8));
                ScriptUtils.executeSqlScript(connection, new EncodedResource(source, StandardCharsets.UTF_8),
                        false, false, "--", i % 2 == 0 ? ";" : ";;", "/*", "*/");
            }
        }
    }

    private void compareSchemas() {
        for (String query : List.of("""
                SELECT TABLE_NAME,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,COLLATION_NAME,EXTRA,COLUMN_COMMENT
                FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME,COLUMN_NAME
                """, """
                SELECT TABLE_NAME,INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME,COLLATION,INDEX_TYPE
                FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME,INDEX_NAME,SEQ_IN_INDEX
                """)) {
            var expected = admin.queryForList(query, fresh);
            assertFalse(expected.isEmpty());
            assertEquals(expected, admin.queryForList(query, upgraded));
        }
    }

    private void seed(JdbcTemplate sql) throws Exception {
        var event = Files.readAllLines(Path.of("src/test/resources/m0/plan.sse")).stream()
                .filter(line -> line.startsWith("data:")).reduce((a,b) -> b).orElseThrow();
        var old = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(event.substring(5));
        old.remove(List.of("planId", "version", "planning", "roomCount", "checkIn", "checkOut"));
        sql.update("""
                INSERT INTO plan_history(id,user_id,start_date,destination,day_num,people,budget,plan_result)
                VALUES(81,17,'2030-04-01','杭州',3,2,2000,?)
                """, old.toString());
        sql.execute("INSERT INTO ai_conversation(id,user_id,title) VALUES(91,17,'旧会话')");
        sql.execute("INSERT INTO ai_message(id,conversation_id,role,content) VALUES(1,91,'user','出发'),(2,91,'assistant','合成回答')");
        sql.execute("INSERT INTO hotel_booking_request(user_id,request_id,request_hash,expires_at,order_id) VALUES(17,'old','test',0,'123')");
        sql.execute("""
                INSERT INTO attraction(id,name,city,country,address,adult_ticket_price,child_ticket_price,
                    longitude,latitude,location,open_time)
                VALUES(1,'合成步道','杭州','中国','测试路',10,0,120,30,POINT(120,30),'全天')
                """);
        sql.execute("""
                INSERT INTO hotel(id,name,type,address,city,price,longitude,latitude,location)
                VALUES(1,'合成客舍',1,'测试路','杭州',300,120,30,POINT(120,30))
                """);
        sql.execute("""
                INSERT INTO hotel_order(order_id,user_id,hotel_id,room_type_id,room_type,night_num,check_in,check_out,
                    total_price,actual_price,payment_method,guest_name,title,book_time)
                VALUES('123',17,1,1,'双人间',1,'2030-04-01','2030-04-02',300,300,'支付宝','合成旅客','合成订单',
                    UTC_TIMESTAMP() + INTERVAL 8 HOUR)
                """);
    }

    private ServletWebServerApplicationContext start() throws Exception {
        var env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        var pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        var args = new java.util.ArrayList<>(List.of(
                "--spring.config.location=file:./src/main/resources/application.yml.example[.yaml]",
                "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + mysql + upgraded + "?serverTimezone=Asia/Shanghai&allowMultiQueries=true",
                "--MYSQL_USERNAME=root", "--MYSQL_PASSWORD=" + password,
                "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=" + redis,
                "--spring.rabbitmq.listener.simple.auto-startup=false", "--spring.rabbitmq.dynamic=false",
                "--spring.rabbitmq.port=1", "--spring.ai.mcp.client.enabled=false",
                "--AI_INTERNAL_URL=http://127.0.0.1:1", "--alipay.gatewayUrl=https://127.0.0.1:1/gateway.do",
                "--ALIPAY_MERCHANT_PRIVATE_KEY=" + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
                "--ALIPAY_PUBLIC_KEY=" + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded())));
        for (String name : List.of("DRUID_USERNAME","DRUID_PASSWORD","RABBITMQ_USERNAME","RABBITMQ_PASSWORD",
                "AI_DASHSCOPE_API_KEY","ZHIPU_API_KEY","DEEPSEEK_API_KEY","DOUBAO_API_KEY","AMAP_MAPS_API_KEY",
                "ALIPAY_APP_ID","ALIPAY_SELLER_ID","ALIPAY_NOTIFY_URL","ALIPAY_RETURN_URL","ALIPAY_FRONTEND_RETURN_URL",
                "ALIYUN_OSS_ACCESS_KEY_ID","ALIYUN_OSS_ACCESS_KEY_SECRET","SMTP_USER","SMTP_PASSWORD",
                "JWT_ACCESS_TOKEN_SECRET","JWT_REFRESH_TOKEN_SECRET","PRICE_SIGN_SECRET_KEY")) {
            args.add("--" + name + "=" + suffix + suffix);
        }
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(ChufalaApplication.class)
                .environment(env).run(args.toArray(String[]::new));
    }

    private HttpResponse<String> get(String path, long user) throws Exception {
        String token = tokens.generateAccessToken(new java.util.HashMap<>(Map.of("userId", user, "status", 1)));
        return client.send(HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode data(String path) throws Exception {
        var response = get(path, 17);
        assertEquals(200, response.statusCode(), path);
        var payload = json.readTree(response.body());
        assertEquals(0, payload.path("code").asInt(-1), path);
        return payload.required("data");
    }

    private void verifyHistory() throws Exception {
        assertTrue(data("/agent/plan/history").toString().contains("杭州"));
        var trip = data("/agent/plan/81");
        assertEquals("81", trip.path("planId").asText());
        assertEquals(1, trip.path("version").asInt());
        assertEquals(3, trip.path("dailySchedules").size());
        assertTrue(data("/agent/chat/history").toString().contains("旧会话"));
        var chat = data("/agent/chat/91");
        assertEquals("合成回答", chat.at("/1/content").asText());
        assertEquals("COMPLETED", chat.at("/1/generationStatus").asText());
        for (String path : List.of("/agent/plan/81", "/agent/chat/91")) {
            var other = get(path, 18);
            assertTrue(other.statusCode() == 404 || (other.statusCode() == 200
                    && json.readTree(other.body()).required("code").asInt() != 0), path);
            assertFalse(other.body().contains("合成回答") || other.body().contains("杭州"));
        }
        Files.writeString(Path.of("target/m6-legacy.json"), trip.toString());
    }

    private void verifyBooking(JdbcTemplate sql) throws Exception {
        String location = "?userLat=30&userLng=120&size=10";
        assertTrue(data("/attraction/list" + location).toString().contains("合成步道"));
        assertTrue(data("/hotels/list" + location).toString().contains("合成客舍"));
        assertTrue(data("/hotelOrders").toString().contains("123"));
        assertTrue(data("/hotelOrders/123").toString().contains("合成客舍"));
        for (int attempt = 0; attempt < 2; attempt++) {
            var form = get("/alipay/pay?bizType=HOTEL&orderId=123", 17);
            assertEquals(200, form.statusCode());
            assertTrue(form.body().contains("<form") && form.body().contains("127.0.0.1:1"));
        }
        assertEquals(List.of("WAIT_PAY"), sql.queryForList("SELECT status FROM pay_record WHERE order_id=123", String.class));
        assertEquals("待支付", sql.queryForObject("SELECT order_status FROM hotel_order WHERE order_id='123'", String.class));
    }
}
