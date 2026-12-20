package com.hope.chufala;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.*;
import com.hope.chufala.agent.*;
import com.hope.chufala.agent.tool.*;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.controller.*;
import com.hope.chufala.hotel.pricing.PriceSignatureService;
import com.hope.chufala.infra.id.RedisIdGenerator;
import com.hope.chufala.infra.storage.AliOssClient;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.mapper.*;
import com.hope.chufala.model.entity.User;
import com.hope.chufala.service.*;
import com.hope.chufala.service.impl.*;
import io.jsonwebtoken.Jwts;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Run only through tests/replay.py --chat with a loopback provider and disposable services. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChatReplayIT {
    private final String url = "http://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_AI_PORT"));
    private final String mysql = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT")) + "/";
    private final String password = System.getenv().getOrDefault("CHUFALA_TEST_MYSQL_PASSWORD", "");
    private final String db = "chat_test_" + UUID.randomUUID().toString().replace("-", "");
    private final JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(mysql, "root", password));
    private final LettuceConnectionFactory connection = new LettuceConnectionFactory("127.0.0.1",
            Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final PlanHistoryServiceImpl plans = new PlanHistoryServiceImpl();
    private final AgentController controller = new AgentController();
    private final AiConversationServiceImpl conversations = new AiConversationServiceImpl();
    private final AiServiceImpl uploads = new AiServiceImpl();
    private final AttachmentServiceImpl attachments = new AttachmentServiceImpl();
    private final IUserService users = mock(IUserService.class);
    private final ChatModel model = mock(ChatModel.class);
    private final long owner = ThreadLocalRandom.current().nextLong(100, Long.MAX_VALUE);
    private StringRedisTemplate redis;
    private ChatStreamManager streams;
    private MockMvc mvc;
    private JdbcTemplate sql;
    private ChatTools tools;

    @BeforeAll
    void setup() throws Exception {
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        streams = new ChatStreamManager(redis, json);
        admin.execute("CREATE DATABASE " + db);
        var source = new DriverManagerDataSource(mysql + db, "root", password);
        sql = new JdbcTemplate(source);
        String schema = Files.readString(Path.of("../db/chufala_db.sql"));
        for (var table : List.of("room", "room_daily_stock", "hotel_order", "hotel_booking_request",
                "plan_history", "ai_message", "ai_conversation", "attachment", "uploaded_file", "spring_ai_chat_memory")) {
            int start = schema.indexOf("CREATE TABLE " + (table.equals("hotel_booking_request") ? table : "`" + table + "`"));
            sql.execute(schema.substring(start, schema.indexOf(";", start)));
        }
        sql.execute("INSERT INTO room(id, hotel_id, name, price, status, bed, people, stock) VALUES(1,1,'双人间',300,1,'双床',2,40)");
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setMapperLocations(new ClassPathResource("com/hope/chufala/mapper/RoomMapper.xml"),
                new ClassPathResource("com/hope/chufala/mapper/RoomDailyStockMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        for (var mapper : List.of(PlanHistoryMapper.class, AiMessageMapper.class, AiConversationMapper.class, AttachmentMapper.class,
                UploadedFileMapper.class, HotelBookingRequestMapper.class, SpringAiChatMemoryMapper.class, HotelOrderMapper.class)) {
            session.getConfiguration().addMapper(mapper);
        }
        setField(plans, "planHistoryMapper", session.getMapper(PlanHistoryMapper.class));
        setField(conversations, "aiMessageMapper", session.getMapper(AiMessageMapper.class));
        setField(conversations, "aiConversationMapper", session.getMapper(AiConversationMapper.class));
        setField(conversations, "memory", session.getMapper(SpringAiChatMemoryMapper.class));
        setField(conversations, "bookings", session.getMapper(HotelBookingRequestMapper.class));
        setField(conversations, "json", json);
        setField(conversations, "streams", streams);
        setField(attachments, "attachmentMapper", session.getMapper(AttachmentMapper.class));
        var files = new UploadedFileServiceImpl();
        for (var target : List.of(uploads, files)) setField(target, "uploadedFileMapper", session.getMapper(UploadedFileMapper.class));
        var oss = mock(AliOssClient.class);
        when(oss.upload(any())).thenReturn("https://example.invalid/0.png", "https://example.invalid/1.png", "https://example.invalid/2.png");
        setField(uploads, "uploadedFileService", files);
        setField(uploads, "aliOSSUtils", oss);
        setField(uploads, "stringRedisTemplate", redis);
        var signer = new PriceSignatureService();
        setField(signer, "secretKey", UUID.randomUUID().toString());
        var orders = new HotelOrderServiceImpl();
        var rooms = new RoomServiceImpl();
        for (var target : List.of(rooms, orders)) {
            setField(target, "roomMapper", session.getMapper(RoomMapper.class));
            setField(target, "roomDailyStockMapper", session.getMapper(RoomDailyStockMapper.class));
            setField(target, "priceSignatureService", signer);
        }
        var ids = mock(RedisIdGenerator.class);
        when(ids.nextId("HotelOrder")).thenReturn(123L);
        setField(orders, "redisIdGenerator", ids);
        setField(orders, "hotelOrderMapper", session.getMapper(HotelOrderMapper.class));
        setField(orders, "requests", session.getMapper(HotelBookingRequestMapper.class));
        setField(orders, "json", json);
        setField(orders, "rabbitTemplate", mock(RabbitTemplate.class));
        var tx = new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(orders);
        proxy.addAdvice(tx);
        var service = (IHotelOrderService) proxy.getProxy();
        var orderController = new HotelOrderController();
        setField(orderController, "hotelOrderService", service);
        var orderTools = new OrderTools();
        var guest = new User();
        guest.setUsername("合成旅客");
        when(users.getUserById(owner)).thenReturn(guest);
        setField(orderTools, "userService", users);
        setField(orderTools, "roomService", rooms);
        setField(orderTools, "hotelOrderService", service);
        var hotelTools = new HotelInfoTools();
        var hotels = mock(IHotelService.class);
        when(hotels.getRoomInfo(1L)).thenThrow(new IllegalStateException("private"));
        setField(hotelTools, "hotelService", hotels);
        tools = new ChatTools(streams, orderTools, new AttractionTools(), new UserInfoTools(), hotelTools, new TimeTools());
        setField(controller, "aiConversationService", conversations);
        setField(controller, "chatStreamManager", streams);
        setField(controller, "aiService", uploads);
        mvc = MockMvcBuilders.standaloneSetup(controller, orderController)
                .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter()).build();
    }

    private void engine(String name) {
        var java = new JavaChatEngine(Map.of("qwen", ChatClient.create(model)), tools);
        var engine = new PythonChatEngine(java, tools, streams, conversations, json,
                url, "python".equals(name) ? "test-only" : "", name, 100);
        setField(controller, "chats", new ChatService(engine, new ModelPolicy(users), plans,
                conversations, attachments, uploads, streams));
    }

    private void login(long id) {
        var claims = Jwts.claims();
        claims.put("userId", id);
        ThreadLocalUtils.set(claims);
    }

    @BeforeEach void reset() { login(owner); engine("python"); }
    @AfterEach void logout() { ThreadLocalUtils.remove(); }
    @AfterAll void close() {
        connection.destroy();
        admin.execute("DROP DATABASE " + db);
    }

    record Reply(String id, String session, MockHttpServletResponse response) {
        String path() { return "/agent/chat/stream/" + id; }
        String events() throws Exception { return response.getContentAsString(StandardCharsets.UTF_8); }
    }

    private Reply submit(String question, String session, List<String> files) throws Exception {
        var response = mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("message",question,"conversationId",session,"fileIds",files))))
                .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn().getResponse();
        var result = new Reply(response.getHeader("X-Message-Id"), response.getHeader("X-Conversation-Id"), response);
        assertNotNull(result.id());
        assertNotNull(result.session());
        return result;
    }

    private String finish(Reply reply, String terminal) throws Exception {
        for (int i=0; i<300; i++) {
            streams.deliverPendingEvents();
            if (reply.events().contains("event:" + terminal) && !Boolean.TRUE.equals(redis.hasKey(
                    "chat:active:" + ThreadLocalUtils.<io.jsonwebtoken.Claims>get().get("userId")))) return reply.events();
            if (reply.events().contains("event:failed") && !"failed".equals(terminal)) break;
            Thread.sleep(30);
        }
        return fail(reply.events());
    }

    private String run(String question, String terminal) throws Exception {
        return finish(submit(question, "", List.of()), terminal);
    }

    private String confirm(String draft) throws Exception {
        var response = mvc.perform(post("/hotelOrders/drafts/{id}/confirm", draft)
                .contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true}"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("data").asText();
    }

    @Test
    void quoteThenExplicitConfirmation() throws Exception {
        var reply = submit("直接下单并付款", "", List.of());
        String events = finish(reply, "complete");
        assertTrue(events.contains("请核对报价"), events);
        assertEquals(1, events.lines().filter("event:bookingDraft"::equals).count());
        assertFalse(events.contains("合成旅客") || events.contains("signature"));
        Files.writeString(Path.of("target/m3-draft.sse"), events);
        var replay = mvc.perform(get(reply.path()).header("Last-Event-ID","2"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(events.substring(events.indexOf("id:3\n")), replay);
        var card = conversations.getConversationById(Long.valueOf(reply.session()), owner).get(1).getDrafts().get(0);
        String id = card.summary().draftId();
        assertEquals(600, card.summary().totalPrice().intValue());
        assertTrue(events.contains(id));
        for (String flag : List.of("false", "1", "\"true\"", "null")) {
            var rejected = assertThrows(jakarta.servlet.ServletException.class, () -> mvc.perform(
                    post("/hotelOrders/drafts/{id}/confirm", id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"confirmed\":" + flag + "}")));
            assertInstanceOf(IllegalArgumentException.class, rejected.getCause());
        }
        login(owner+1);
        assertInstanceOf(ResourceNotFoundException.class,
                assertThrows(jakarta.servlet.ServletException.class, () -> confirm(id)).getCause());
        mvc.perform(get(reply.path()).accept(MediaType.TEXT_EVENT_STREAM)).andExpect(status().isNotFound());
        assertThrows(ResourceNotFoundException.class, () -> controller.cancelChat(reply.id()));
        assertThrows(ResourceNotFoundException.class, () -> controller.getChatById(Long.valueOf(reply.session())));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM hotel_order",Integer.class));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM room_daily_stock",Integer.class));
        var pool = Executors.newFixedThreadPool(20);
        try {
            var barrier = new CyclicBarrier(20);
            List<Future<String>> results = new ArrayList<>();
            for (int i=0; i<20; i++) results.add(pool.submit(() -> {
                login(owner);
                try { barrier.await(10,TimeUnit.SECONDS); return confirm(id); }
                finally { logout(); }
            }));
            for (var value : results) assertEquals("123",value.get(30,TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
        assertTrue(run("订单","complete").contains("没有该订单"));
        login(owner);
        assertEquals("123",confirm(id));
        assertEquals(1,sql.queryForObject("SELECT COUNT(*) FROM hotel_order",Integer.class));
        assertEquals(2,sql.queryForObject("SELECT COUNT(*) FROM room_daily_stock WHERE available_stock=39",Integer.class));
        redis.delete("chat:events:" + reply.id());
        mvc.perform(get(reply.path()).header("Last-Event-ID","1").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound());
        var saved = mvc.perform(get("/agent/chat/" + reply.session())).andReturn().getResponse();
        assertEquals("123",json.readTree(saved.getContentAsByteArray()).at("/data/1/drafts/0/orderId").asText());
    }

    @Test
    void contextAcrossFailuresAndRollback() throws Exception {
        var first = submit("重试","", List.of());
        assertTrue(finish(first,"complete").contains("已恢复"));
        var session = first.session();
        assertTrue(finish(submit("中断",session,List.of()),"failed").contains("已有回复"));
        var paused = submit("停止",session,List.of());
        for (int i=0; i<150 && !paused.events().contains("保留片段"); i++) {
            streams.deliverPendingEvents();
            Thread.sleep(30);
        }
        mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"重复\"}")).andExpect(status().isTooManyRequests());
        mvc.perform(delete(paused.path())).andExpect(status().isOk());
        assertTrue(finish(paused,"cancelled").contains("保留片段"));
        Files.writeString(Path.of("target/m3-cancelled.sse"),paused.events());
        assertTrue(finish(submit("追问",session,List.of()),"complete").contains("追问成功"));
        engine("java");
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            var prompt = invocation.<Prompt>getArgument(0);
            assertEquals(List.of("重试","已恢复","追问","追问成功","回退"),
                    prompt.getInstructions().stream().skip(1).map(m -> m.getText()).toList());
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("继续")))));
        });
        assertTrue(finish(submit("回退",session,List.of()),"complete").contains("继续"));
        var list = conversations.getConversationById(Long.valueOf(session), owner);
        assertEquals("FAILED",list.get(3).getGenerationStatus());
        assertEquals("CANCELLED",list.get(5).getGenerationStatus());
        sql.update("INSERT INTO spring_ai_chat_memory(conversation_id,content,type,timestamp) VALUES(?, 'old', 'USER', now())",session);
        mvc.perform(delete("/agent/chat/" + session));
        assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM spring_ai_chat_memory",Integer.class));
        mvc.perform(get(first.path()).accept(MediaType.TEXT_EVENT_STREAM)).andExpect(status().isNotFound());
    }

    @Test
    void rejectInvalidInputsAndEntitlements() throws Exception {
        for (var input : List.of("{\"message\":\"x\",\"fileIds\":[\"1\",\"1\"]}", "{\"message\":\"\"}")) {
            mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON).content(input))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"x\",\"model\":\"deepseek\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"x\",\"fileIds\":[\"9999\"]}")).andExpect(status().isNotFound());
        var tooLarge = new MockMultipartFile("files", "extra.jpg", "image/jpeg", new byte[5*1024*1024+1]);
        assertThrows(IllegalArgumentException.class, () -> controller.uploadChatImage(new MockMultipartFile[]{tooLarge}));
    }

    @Test
    void selectedLegacyTripReachesPythonOnce() throws Exception {
        var data = Files.readAllLines(Path.of("src/test/resources/m0/plan.sse")).stream()
                .filter(line -> line.startsWith("data:")).reduce((a,b) -> b).orElseThrow().substring(5);
        var trip = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(data);
        trip.remove(List.of("roomCount","checkIn","checkOut","planId"));
        sql.update("""
                INSERT INTO plan_history(id,user_id,start_date,destination,day_num,people,budget,plan_result)
                VALUES(81,?,'2030-04-01','杭州',3,2,2000,?)
                """,owner,trip.toString());
        var body = "{\"message\":\"旧行程预算和天气\",\"planId\":\"81\"}";
        login(owner+1);
        mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound());
        login(owner);
        var response = mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse();
        var reply = new Reply(response.getHeader("X-Message-Id"), response.getHeader("X-Conversation-Id"), response);
        assertTrue(finish(reply,"complete").contains("缺餐饮费用"));
    }

    @Test
    void ownedAttachments() throws Exception {
        var upload = multipart("/agent/chat-image");
        for (int i=0; i<3; i++) upload.file(new MockMultipartFile("files", i+".png", "image/png", new byte[]{(byte)i}));
        var res = mvc.perform(upload).andReturn().getResponse();
        var ids = List.of(json.treeToValue(json.readTree(res.getContentAsByteArray()).get("data"),String[].class));
        assertThrows(ResourceNotFoundException.class, () -> uploads.getFilesByIds(ids,owner+1));
        assertTrue(finish(submit("图片","",ids),"complete").contains("三张图片"));
        assertEquals(3, sql.queryForObject("SELECT COUNT(*) FROM attachment",Integer.class));
    }

    @Test
    void protocolAndToolFaults() throws Exception {
        assertTrue(run("工具故障","complete").contains("查询不可用"));
        assertEquals(1,run("重复","complete").lines().filter("event:delta"::equals).count());
        for (var name : List.of("越权","乱序","伪造","过期批次","超长","伪卡","禁止重试")) {
            String failed = run(name,"failed");
            assertEquals(name.equals("禁止重试"),failed.contains("甲"),name);
        }
    }

    @Test
    void providerFailureAfterToolCannotReplayTheQuote() throws Exception {
        var reply = submit("报价后失联", "", List.of());
        var events = finish(reply, "failed");
        assertEquals(1, events.lines().filter("event:bookingDraft"::equals).count());
        var saved = conversations.getConversationById(Long.valueOf(reply.session()), owner).get(1);
        assertEquals("FAILED", saved.getGenerationStatus());
        assertEquals(1, saved.getDrafts().size());
        assertNull(saved.getDrafts().get(0).orderId());
    }

    @Test
    void orphanedMessage() {
        var session = conversations.createConversationAndSaveFirstMessage(owner,"中途退出").get("conversationId");
        var id = conversations.createAssistantMessageDraft(session.toString());
        streams.create(id,owner,session.toString());
        conversations.savePartial(id,"部分回答");
        sql.update("UPDATE ai_message SET create_time=NOW()-INTERVAL 7 MINUTE WHERE id=?",id);
        conversations.expireInterruptedMessages();
        var row = conversations.getConversationById(session,owner).stream()
                .filter(m -> m.getId().toString().equals(id)).findFirst().orElseThrow();
        assertEquals("FAILED",row.getGenerationStatus());
        assertEquals("部分回答",row.getContent());
        streams.publish(id, "delta", "迟到");
        assertTrue(redis.opsForList().index("chat:events:"+id,-1).contains("failed"));
        streams.forget(id);
        streams.publish(id, "complete", "");
        assertFalse(redis.hasKey("chat:events:" + id));
    }
}
