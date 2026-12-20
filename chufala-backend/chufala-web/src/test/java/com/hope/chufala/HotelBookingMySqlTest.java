package com.hope.chufala;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.hotel.pricing.PriceSignatureService;
import com.hope.chufala.infra.id.RedisIdGenerator;
import com.hope.chufala.mapper.*;
import com.hope.chufala.model.dto.CreateHotelOrderRequest;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import java.time.LocalDateTime;
import com.hope.chufala.service.impl.AiConversationServiceImpl;
import com.hope.chufala.service.impl.HotelOrderServiceImpl;
import com.hope.chufala.service.impl.RoomServiceImpl;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.HashSet;
import java.util.UUID;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** 仅在显式指定的本机测试实例内创建随机独立库，不使用应用数据源。 */
@EnabledIfEnvironmentVariable(named = "CHUFALA_TEST_MYSQL_PORT", matches = "[0-9]+")
class HotelBookingMySqlTest {
    private final HotelOrderServiceImpl service = new HotelOrderServiceImpl();
    private final RoomServiceImpl rooms = new RoomServiceImpl();
    private final LocalDate start = LocalDate.now().plusDays(5);
    private TransactionTemplate tx;
    private JdbcTemplate sql;

    @Test
    void concurrentConfirmationAndLostResponse() throws Exception {
        String url = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT")) + "/";
        String password = System.getenv().getOrDefault("CHUFALA_TEST_MYSQL_PASSWORD", "");
        String db = "booking_test_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "root", password));
        admin.execute("CREATE DATABASE " + db);
        try {
            setup(new DriverManagerDataSource(url + db, "root", password));
            var request = quote();
            var draft = service.createChatDraft(request, 7L, 42L, "call-a");
            assertEquals(draft.draftId(), race(() -> service.createChatDraft(quote(), 7L, 42L, "call-a").draftId()));
            assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM hotel_booking_request", Integer.class));
            assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM room_daily_stock WHERE available_stock<>40", Integer.class));
            assertEquals(0, orders());
            assertThrows(RuntimeException.class, () -> service.confirmDraft(draft.draftId(), 8L));
            String id = race(() -> service.confirmDraft(draft.draftId(), 7L));
            sql.update("UPDATE hotel_booking_request SET expires_at=0 WHERE request_id=?", draft.draftId());
            service.purgeExpiredDrafts();
            assertEquals(id, tx.execute(s -> service.confirmDraft(draft.draftId(), 7L)));
            assertEquals(1, orders());
            assertStock(39);
            var web = quote();
            String next = race(() -> service.createHotelOrder(web, 7L));
            assertNotEquals(id, next);
            assertEquals(2, orders());
            assertStock(38);
            web.setGuestName("乙");
            assertThrows(IllegalArgumentException.class, () -> tx.execute(s -> service.createHotelOrder(web, 7L)));

            var expired = service.createDraft(quote(), 7L);
            sql.update("UPDATE hotel_booking_request SET expires_at=0 WHERE request_id=?", expired.draftId());
            assertThrows(IllegalArgumentException.class, () -> tx.execute(s -> service.confirmDraft(expired.draftId(), 7L)));
            var changed = service.createDraft(quote(), 7L);
            sql.update("UPDATE room SET price=400");
            assertThrows(IllegalArgumentException.class, () -> tx.execute(s -> service.confirmDraft(changed.draftId(), 7L)));
            var tampered = service.createDraft(quote(), 7L);
            sql.update("UPDATE hotel_booking_request SET draft_json=JSON_SET(draft_json,'$.signature','invalid') WHERE request_id=?", tampered.draftId());
            assertThrows(com.hope.chufala.common.exception.InvalidSignatureException.class,
                    () -> tx.execute(s -> service.confirmDraft(tampered.draftId(), 7L)));
            var insufficient = quote();
            var lowStock = service.createDraft(insufficient, 7L);
            sql.update("UPDATE room_daily_stock SET available_stock=0 WHERE stay_date=?", start.plusDays(1));
            assertThrows(IllegalArgumentException.class, () -> tx.execute(s -> service.confirmDraft(lowStock.draftId(), 7L)));
            assertThrows(IllegalArgumentException.class, () -> tx.execute(s -> service.createHotelOrder(insufficient, 7L)));
            assertEquals(38, sql.queryForObject("SELECT available_stock FROM room_daily_stock WHERE stay_date=?", Integer.class, start));
            assertEquals(2, orders());
        } finally {
            admin.execute("DROP DATABASE " + db);
        }
    }

    private void setup(DriverManagerDataSource dataSource) throws Exception {
        sql = new JdbcTemplate(dataSource);
        String schema = Files.readString(Path.of("../db/chufala_db.sql"));
        for (String table : new String[]{"room", "hotel_order", "room_daily_stock"}) {
            int begin = schema.indexOf("CREATE TABLE `" + table + "`");
            sql.execute(schema.substring(begin, schema.indexOf(";", begin)));
        }
        sql.execute(Files.readString(Path.of("../db/migration/20261219_booking.sql")));
        sql.execute(Files.readString(Path.of("../db/migration/20261220_chat.sql")));
        for (String table : new String[]{"ai_message", "plan_history", "pay_record"}) {
            int begin = schema.indexOf("CREATE TABLE `" + table + "`");
            sql.execute(schema.substring(begin, schema.indexOf(";", begin)));
        }
        for (var ddl : Files.readString(Path.of("../db/migration/20261220_trip.sql")).split(";"))
            if (!ddl.isBlank()) sql.execute(ddl);
        String preference = Files.readString(Path.of("../db/migration/20261220_preference.sql")).strip();
        assertTrue(schema.contains(preference));
        sql.execute(preference);
        sql.execute("ALTER TABLE ai_message DROP generation_status");
        sql.execute("ALTER TABLE plan_history DROP task_id");
        sql.execute("ALTER TABLE pay_record DROP INDEX idx_refund_due, DROP refund_attempts, DROP refund_next_at");
        for (String migration : new String[]{"agent", "refund"}) {
            for (var statement : Files.readString(Path.of("../db/migration/20261219_" + migration + ".sql")).split(";")) {
                if (!statement.isBlank()) sql.execute(statement);
            }
        }
        sql.execute("INSERT INTO room(id, hotel_id, name, price, status, bed, people, stock) VALUES(1,1,'双人间',300,1,'双床',2,40)");
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("com/hope/chufala/mapper/RoomMapper.xml"),
                new ClassPathResource("com/hope/chufala/mapper/RoomDailyStockMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        session.getConfiguration().addMapper(HotelBookingRequestMapper.class);
        session.getConfiguration().addMapper(HotelOrderMapper.class);
        verifyMessageAndRefundMappers(session);
        verifyPlanHistory(session);
        var signer = new PriceSignatureService();
        setField(signer, "secretKey", UUID.randomUUID().toString());
        for (Object target : new Object[]{rooms, service}) {
            setField(target, "roomMapper", session.getMapper(RoomMapper.class));
            setField(target, "roomDailyStockMapper", session.getMapper(RoomDailyStockMapper.class));
            setField(target, "priceSignatureService", signer);
        }
        var ids = mock(RedisIdGenerator.class);
        var counter = new AtomicLong(100);
        when(ids.nextId(anyString())).thenAnswer(call -> counter.incrementAndGet());
        setField(service, "redisIdGenerator", ids);
        setField(service, "hotelOrderMapper", session.getMapper(HotelOrderMapper.class));
        setField(service, "requests", session.getMapper(HotelBookingRequestMapper.class));
        setField(service, "json", new ObjectMapper().findAndRegisterModules());
        var mq = mock(RabbitTemplate.class);
        doThrow(new AmqpException("模拟投递失败")).when(mq)
                .convertAndSend(anyString(), anyString(), any(Object.class), any(MessagePostProcessor.class));
        setField(service, "rabbitTemplate", mq);
    }

    private void verifyPlanHistory(SqlSessionTemplate session) throws Exception {
        session.getConfiguration().addMapper(PlanHistoryMapper.class);
        var service = new PlanHistoryServiceImpl();
        setField(service, "planHistoryMapper", session.getMapper(PlanHistoryMapper.class));
        var json = new ObjectMapper().findAndRegisterModules();
        var plan = json.readValue(getClass().getResource("/m0/request.json"), UserPlanDTO.class);
        plan.validate();
        var fixture = new ClassPathResource("m0/plan.sse").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var data = fixture.lines().filter(line -> line.startsWith("data:")).reduce((a, b) -> b).orElseThrow();
        var result = json.readValue(data.substring(5), TravelItineraryVO.class);
        result.setPlanId(null);
        var task = UUID.randomUUID().toString();
        var first = service.addHistory(task, 17L, LocalDateTime.now(), plan, "湖畔步道", result);
        var duplicate = service.addHistory(task, 17L, LocalDateTime.now(), plan, "其他行程", new TravelItineraryVO());
        assertEquals(first, duplicate);
        assertEquals(first, service.findByTaskId(task, 17L));
        assertNull(service.findByTaskId(task, 18L));
        assertEquals(1, service.queryHistory(17L).size());
        var id = Long.valueOf(first.getPlanId());
        assertEquals(first, service.queryPlanResult(id, 17L));
        String context = service.getPlanContentById(id, 17L);
        for (String fact : new String[]{"湖滨客舍", "茶山小院", "870", "餐饮费用"}) assertTrue(context.contains(fact));
    }

    private void verifyMessageAndRefundMappers(SqlSessionTemplate session) {
        session.getConfiguration().addMapper(AiMessageMapper.class);
        var messages = session.getMapper(AiMessageMapper.class);
        var conversation = new AiConversationServiceImpl();
        setField(conversation, "aiMessageMapper", messages);
        for (String status : new String[]{"COMPLETED", "FAILED", "CANCELLED"}) {
            String id = conversation.createAssistantMessageDraft("1");
            assertEquals("GENERATING", messages.selectById(id).getGenerationStatus());
            if ("CANCELLED".equals(status)) conversation.cancelAssistantMessage(id, "片段");
            else conversation.updateAssistantMessageContent(id, "片段", "COMPLETED".equals(status));
            assertEquals(status, messages.selectById(id).getGenerationStatus());
            assertThrows(IllegalStateException.class, () -> conversation.updateAssistantMessageContent(id, "", true));
        }
        session.getConfiguration().addMapper(HotelRefundMapper.class);
        var refunds = session.getMapper(HotelRefundMapper.class);
        sql.execute("""
                INSERT INTO pay_record(id,user_id,biz_type,order_id,status,trade_no,money)
                VALUES(1,7,'hotel',100,'REFUND_REQUIRED','trade',12.50)
                """);
        var payment = refunds.due().get(0);
        assertEquals(1, refunds.claim(payment.getId()));
        assertEquals(0, refunds.claim(payment.getId()));
        assertTrue(refunds.listForUser(8L, Long.MAX_VALUE).isEmpty());
        refunds.recordOutcome(100L, "hotel-100", "CONFIRMED");
        assertEquals(1, refunds.markRefunded(payment));
        assertEquals("CONFIRMED", refunds.listForUser(7L, Long.MAX_VALUE).get(0).lastOutcome());
    }

    private CreateHotelOrderRequest quote() {
        var price = rooms.calculateRoomTotalPrice(1L, start, start.plusDays(2), 1);
        return new CreateHotelOrderRequest(price.get("data"), price.get("signature"), "甲", null, null, null, null);
    }

    private int orders() {
        return sql.queryForObject("SELECT COUNT(*) FROM hotel_order", Integer.class);
    }

    private void assertStock(int expected) {
        assertEquals(2, sql.queryForObject("SELECT COUNT(*) FROM room_daily_stock WHERE available_stock=?", Integer.class, expected));
    }

    private String race(Supplier<String> operation) throws Exception {
        var pool = Executors.newFixedThreadPool(20);
        try {
            var barrier = new CyclicBarrier(20);
            var results = new ArrayList<Future<String>>();
            for (int i = 0; i < 20; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return tx.execute(s -> operation.get());
                }));
            }
            var ids = new HashSet<String>();
            for (var result : results) ids.add(result.get(30, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
            return ids.iterator().next();
        } finally {
            pool.shutdownNow();
        }
    }
}
