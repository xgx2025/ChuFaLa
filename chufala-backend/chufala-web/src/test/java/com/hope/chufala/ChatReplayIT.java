package com.hope.chufala;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.*;
import com.hope.chufala.agent.*;
import com.hope.chufala.agent.tool.*;
import com.hope.chufala.agent.node.*;
import com.hope.chufala.config.ThreadPoolConfig;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.vo.*;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Run through tests/replay.py with a loopback AI service and disposable databases. */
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
    private final long owner = ThreadLocalRandom.current().nextLong(100, Long.MAX_VALUE);
    private StringRedisTemplate redis;
    private ChatStreamManager streams;
    private MockMvc mvc;
    private JdbcTemplate sql;
    private ChatTools tools;
    private TravelPreferenceService preferences;
    private TripAdjustments adjustments;
    private final IAttractionService attractions = mock(IAttractionService.class);
    private final IHotelService lodging = mock(IHotelService.class);
    private final org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor nodes = new ThreadPoolConfig().planNodeExecutor();
    private RedisPlanTaskStore tasks;
    private String tripId;
    private String taskId;
    private String accepted;
    private String conversation;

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
                "hotel", "hotel_image", "travel_preference", "plan_history", "plan_version", "plan_proposal", "ai_message", "ai_conversation", "attachment", "uploaded_file", "spring_ai_chat_memory")) {
            int start = schema.indexOf("CREATE TABLE " + (table.equals("hotel_booking_request") ? table : "`" + table + "`"));
            sql.execute(schema.substring(start, schema.indexOf(";", start)));
        }
        sql.execute("INSERT INTO room(id, hotel_id, name, price, status, bed, people, stock) VALUES(1,1,'双人间',300,1,'双床',2,40)");
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setMapperLocations(new ClassPathResource("com/hope/chufala/mapper/HotelMapper.xml"),
                new ClassPathResource("com/hope/chufala/mapper/RoomMapper.xml"),
                new ClassPathResource("com/hope/chufala/mapper/RoomDailyStockMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        for (var mapper : List.of(TravelPreferenceMapper.class, PlanHistoryMapper.class, AiMessageMapper.class, AiConversationMapper.class, AttachmentMapper.class,
                UploadedFileMapper.class, HotelBookingRequestMapper.class, SpringAiChatMemoryMapper.class, HotelOrderMapper.class)) {
            session.getConfiguration().addMapper(mapper);
        }
        preferences = new TravelPreferenceService(session.getMapper(TravelPreferenceMapper.class));
        setField(controller, "preferences", preferences);
        setField(plans, "planHistoryMapper", session.getMapper(PlanHistoryMapper.class));
        setField(conversations, "trips", session.getMapper(PlanHistoryMapper.class));
        setField(conversations, "aiMessageMapper", session.getMapper(AiMessageMapper.class));
        setField(conversations, "aiConversationMapper", session.getMapper(AiConversationMapper.class));
        setField(conversations, "memory", session.getMapper(SpringAiChatMemoryMapper.class));
        setField(conversations, "bookings", session.getMapper(HotelBookingRequestMapper.class));
        setField(conversations, "json", json);
        setField(conversations, "streams", streams);
        setField(attachments, "attachmentMapper", session.getMapper(AttachmentMapper.class));
        setField(conversations, "attachments", session.getMapper(AttachmentMapper.class));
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
        var chatProxy = new ProxyFactory(conversations);
        chatProxy.addAdvice(tx);
        chatWriter = (IAiConversationService) chatProxy.getProxy();
        tasks = new RedisPlanTaskStore(redis,json);
        var map = mock(QWeatherClient.class);
        when(map.getWeather("杭州")).thenReturn("{}");
        when(map.getWeather("苏州")).thenReturn("""
                {"days":[{"forecastStartTime":"2030-04-01T00:00+08:00","daytime":{"condition":{"text":"合成晴"}},
                "temperatureMax":{"value":20,"unit":"°C"},"temperatureMin":{"value":15,"unit":"°C"}}]}
                """);
        var python = new PythonPlanClient(attractions,lodging,new ForecastService(map,json),tasks);
        setField(python,"url",url);
        setField(python,"token","test-only");
        var adjust = new ProxyFactory(new TripAdjustments(plans,session.getMapper(PlanHistoryMapper.class),attractions,python,json));
        adjust.setProxyTargetClass(true);
        adjust.addAdvice(tx);
        adjustments = (TripAdjustments) adjust.getProxy();
        setField(controller,"adjustments",adjustments);
        setField(controller,"planHistoryService",plans);
        nodes.initialize();
        var worker = new AgentService();
        var progress = new PlanProgressStreamManager(tasks);
        setField(worker,"executor",nodes);
        setField(worker,"planTaskStore",tasks);
        setField(worker,"planHistoryService",plans);
        setField(worker,"planProgressStreamManager",progress);
        setField(worker,"python",python);
        setField(controller,"planning",new PlanningService(worker,tasks,progress,plans));
        sql.execute("""
                INSERT INTO hotel(id,name,type,address,city,price,longitude,latitude,location)
                VALUES(1,'湖滨客舍',1,'合成地址','杭州',999,120,30,POINT(120,30))
                """);
        when(lodging.findTripRooms(any())).thenAnswer(call -> session.getMapper(HotelMapper.class).findTripRooms(call.getArgument(0)));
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
        var places = new AttractionTools();
        setField(places, "attractionService", attractions);
        tools = new ChatTools(streams, orderTools, places, new UserInfoTools(), hotelTools, new TimeTools(),
                new LiveTravelTools(new ForecastService(map, json), rooms));
        setField(controller, "aiConversationService", conversations);
        setField(controller, "chatStreamManager", streams);
        setField(controller, "aiService", uploads);
        mvc = MockMvcBuilders.standaloneSetup(controller, orderController, new TravelPreferenceController(preferences))
                .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        // 与应用的 ISO 日期保持一致，浏览器回放直接消费历史接口的响应体。
                        new MappingJackson2HttpMessageConverter(json.copy()
                                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS))).build();
    }

    private IAiConversationService chatWriter;

    private void engine(String endpoint) {
        var engine = new PythonChatEngine(tools, streams, conversations, json, endpoint, "test-only");
        if (System.getenv("CHUFALA_TEST_POOL") != null && endpoint.equals(url)) {
            setField(engine, "endpoints", new com.hope.chufala.agent.PythonEndpoints(
                    System.getenv("CHUFALA_TEST_POOL"), "test-only"));
        }
        setField(engine,"adjustments",adjustments);
        setField(controller, "chats", new ChatService(engine, new ModelPolicy(users), plans,
                chatWriter, attachments, uploads, streams, preferences));
    }

    private void login(long id) {
        var claims = Jwts.claims();
        claims.put("userId", id);
        ThreadLocalUtils.set(claims);
    }

    @BeforeEach void reset() { login(owner); engine(url); }
    @AfterEach void logout() { ThreadLocalUtils.remove(); }
    @AfterAll void close() {
        nodes.shutdown();
        tasks.stopHeartbeat();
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
        int limit = "1".equals(System.getenv("CHUFALA_LOCAL_QWEN")) ? 2600 : 300;
        for (int i=0; i<limit; i++) {
            streams.deliverPendingEvents();
            if (reply.events().contains("event:" + terminal) && !Boolean.TRUE.equals(redis.hasKey(
                    "chat:active:" + ThreadLocalUtils.<io.jsonwebtoken.Claims>get().get("userId")))) return reply.events();
            if (reply.events().contains("event:failed") && !"failed".equals(terminal)) break;
            Thread.sleep(30);
        }
        return fail("1".equals(System.getenv("CHUFALA_LOCAL_QWEN")) ? "本地模型未按期完成" : reply.events());
    }

    private String run(String question, String terminal) throws Exception {
        return finish(submit(question, "", List.of()), terminal);
    }

    @Test
    void badPhotoRollsBackBothContentAndAttachments() {
        var first = chatWriter.createConversationAndSaveFirstMessage(owner, "回滚配图");
        String session = first.get("conversationId").toString();
        String id = chatWriter.createAssistantMessageDraft(session);
        var valid = new AttractionPhotoVO("袁家界",
                "https://chufala.oss-cn-shenzhen.aliyuncs.com/00000000-0000-4000-8000-000000000001.jpg");
        assertThrows(IllegalArgumentException.class, () -> chatWriter.completeWithPhotos(id, "配图回答",
                List.of(valid, new AttractionPhotoVO("天子山", "https://tracker.invalid/photo.png"))));
        chatWriter.updateAssistantMessageContent(id, "保留正文", true);
        var row = conversations.getConversationById(Long.valueOf(session), owner).get(1);
        assertEquals("保留正文", row.getContent());
        assertNull(row.getPhotos());
    }

    @Test
    void photosFollowToolNamesAcrossReplayAndHistory() throws Exception {
        var rows = new ArrayList<AttractionInfoVO>();
        for (var name : List.of("金鞭溪", "天子山", "张家界国家森林公园", "袁家界")) {
            var row = new AttractionInfoVO();
            row.setId(String.valueOf(rows.size() + 1));
            row.setName(name);
            row.setImage(rows.isEmpty() ? "https://tracker.invalid/p.jpg"
                    : "https://chufala.oss-cn-shenzhen.aliyuncs.com/00000000-0000-4000-8000-00000000000" + rows.size() + ".jpg");
            rows.add(row);
        }
        when(attractions.queryAttractionByCity("张家界")).thenReturn(rows);
        var reply = submit("第一次去张家界，推荐哪些景点？", "", List.of());
        String events = finish(reply, "complete");
        int terminal = events.indexOf("event:complete");
        assertTrue(events.contains("ATTRACTIONS") && events.contains("DONE"));
        var places = conversations.getConversationById(Long.valueOf(reply.session()), owner)
                .get(1).getProgress().steps().get(0);
        assertEquals("张家界", places.detail().subject());
        assertEquals(List.of("金鞭溪", "天子山", "张家界国家森林公园", "袁家界"), places.detail().items());
        assertTrue(places.elapsedMs() >= 0);
        assertFalse(events.substring(0, terminal).contains("aliyuncs") || events.contains("tracker.invalid"));
        String data = events.substring(terminal).lines().filter(s -> s.startsWith("data:")).findFirst().orElseThrow();
        var snapshot = json.readTree(json.readTree(data.substring(5)).textValue());
        assertEquals(reply.id(), snapshot.get("messageId").asText());
        assertEquals(reply.session(), snapshot.get("conversationId").asText());
        var photos = snapshot.required("photos");
        assertEquals(3, photos.size());
        assertEquals(rows.get(2).getImage(), photos.get(0).required("url").asText());
        assertEquals(rows.get(3).getImage(), photos.get(1).required("url").asText());
        assertEquals("天子山", photos.get(2).required("name").asText());
        String replay = mvc.perform(get(reply.path()).header("Last-Event-ID", "3"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(events.substring(events.indexOf("id:4\n")), replay);
        streams.forget(reply.id());
        var saved = conversations.getConversationById(Long.valueOf(reply.session()), owner);
        assertNull(saved.get(0).getPhotos());
        assertEquals(photos, json.valueToTree(saved.get(1).getPhotos()));
        assertFalse(saved.get(1).getContent().contains("aliyuncs"));
        var history = mvc.perform(get("/agent/chat/" + reply.session())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertEquals(photos, json.readTree(history).at("/data/1/photos"));
        Files.writeString(Path.of("target/chat-photos.json"), json.writeValueAsString(
                Map.of("sse", events, "history", json.readTree(history))));
        var followup = submit("展示一下图片", reply.session(), List.of());
        assertTrue(finish(followup, "complete").contains("aliyuncs"));
        var next = conversations.getConversationById(Long.valueOf(reply.session()), owner).get(3);
        assertEquals(List.of("袁家界", "天子山"), next.getPhotos().stream().map(AttractionPhotoVO::name).toList());
        assertFalse(run("张家界推荐景点，不要图", "complete").contains("aliyuncs"));
        var partial = submit("展示张家界七张照片", "", List.of());
        var partialEvents = finish(partial, "complete");
        assertTrue(partialEvents.contains("只匹配到 3 张"));
        assertTrue(conversations.getConversationById(Long.valueOf(partial.session()), owner)
                .get(1).getContent().contains("其他图片暂不可用"));
        for (String name : List.of("金鞭溪", "黄石寨", "十里画廊", "天门山")) {
            var row = new AttractionInfoVO();
            row.setId(String.valueOf(rows.size() + 1));
            row.setName(name);
            row.setImage("https://chufala.oss-cn-shenzhen.aliyuncs.com/00000000-0000-4000-8000-00000000000" + rows.size() + ".jpg");
            rows.add(row);
        }
        rows.remove(0);
        var seven = submit("展示一下张家界这七个景点的图片", "", List.of());
        var full = finish(seven, "complete");
        String restored = mvc.perform(get(seven.path()).header("Last-Event-ID", "3"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(full.substring(full.indexOf("id:4\n")), restored);
        streams.forget(seven.id());
        var stored = json.readTree(mvc.perform(get("/agent/chat/" + seven.session())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        var all = stored.at("/data/1/photos");
        assertEquals(7, all.size());
        assertEquals(List.of("张家界国家森林公园", "袁家界", "天子山", "金鞭溪", "黄石寨", "十里画廊", "天门山"),
                all.findValuesAsText("name"));
        for (var photo : all) assertTrue(restored.contains(photo.get("url").asText()));
        Files.writeString(Path.of("target/chat-seven.json"), json.writeValueAsString(
                Map.of("sse", full, "history", stored)));
        assertTrue(run("展示张家界九张图片", "complete").contains("最多提供 8 张"));
        login(owner + 1);
        mvc.perform(get(followup.path()).accept(MediaType.TEXT_EVENT_STREAM)).andExpect(status().isNotFound());
        assertThrows(ResourceNotFoundException.class, () -> controller.getChatById(Long.valueOf(reply.session())));
    }

    @Test
    void localTravelAnswer() throws Exception {
        var answer = submit("春天出门踏青，给我两条随身物品建议，限五十字。", "", List.of());
        var events = finish(answer, "complete");
        assertEquals(1, events.lines().filter("event:complete"::equals).count());
        var saved = conversations.getConversationById(Long.valueOf(answer.session()), owner).get(1);
        assertFalse(saved.getContent().isBlank());
        assertEquals("COMPLETED", saved.getGenerationStatus());
        assertTrue(saved.getDrafts() == null || saved.getDrafts().isEmpty());
    }

    @Test
    void weatherWithAndWithoutLocation() throws Exception {
        String scoped = run("苏州四月一日天气", "complete");
        assertTrue(scoped.contains("无法核实") || scoped.contains("和风天气"));
        String missing = run("天气怎么样？", "complete");
        assertTrue(missing.contains("无法核实"));
    }

    private String confirm(String draft) throws Exception {
        var response = mvc.perform(post("/hotelOrders/drafts/{id}/confirm", draft)
                .contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true}"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("data").asText();
    }

    private Reply tripChat(String message, List<String> locked) throws Exception {
        var response = mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("message",message,"planId",tripId,
                        "baseVersion",plans.findByTaskId(taskId,owner).getVersion(),"lockedIds",locked,"conversationId",conversation == null ? "" : conversation))))
                .andExpect(status().isOk()).andReturn().getResponse();
        conversation = response.getHeader("X-Conversation-Id");
        return new Reply(response.getHeader("X-Message-Id"),conversation,response);
    }

    private JsonNode decision(String id,String action,int version,int status) throws Exception {
        var response = mvc.perform(post("/agent/plan/"+tripId+"/proposals/"+id+"/"+action)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                        "confirmed",true,"baseVersion",version)))).andExpect(status().is(status)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private String proposal() throws Exception {
        var reply = tripChat("第二天下雨，只换上午的室外景点",List.of("15"));
        String events = finish(reply,"complete");
        assertEquals(1,events.lines().filter("event:tripProposal"::equals).count(),events);
        var replay = mvc.perform(get(reply.path()).header("Last-Event-ID","1"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(events.substring(events.indexOf("id:2\n")),replay);
        var list = conversations.getConversationById(Long.valueOf(conversation),owner);
        var card = list.get(list.size()-1).getProposal();
        var plan = list.get(list.size()-1).getProgress().steps().get(0);
        assertEquals(ChatProgress.Kind.TRIP, plan.kind());
        assertEquals("第 2 天", plan.detail().subject());
        assertEquals("丝绸博物馆", plan.detail().items().get(0));
        assertEquals("PENDING",card.status());
        assertEquals("茶园",card.diff().before().stops().get(0).name());
        assertEquals("丝绸博物馆",card.diff().after().stops().get(0).name());
        assertEquals(card.diff().before().stops().get(1),card.diff().after().stops().get(1));
        assertEquals(card.diff().before().hotels(),card.diff().after().hotels());
        assertEquals(40.0,card.diff().before().total()-card.diff().after().total());
        if (card.baseVersion() == 1) Files.writeString(Path.of("target/m4-proposal.sse"),events);
        return card.proposalId();
    }

    private static final String SETTINGS = "/agent/preferences";

    private JsonNode settings(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder action,
                              Object body, int status) throws Exception {
        if (body != null) action.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        var response = mvc.perform(action).andExpect(status().is(status)).andReturn().getResponse();
        if (status == 200) assertEquals("no-store", response.getHeader("Cache-Control"));
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    @Test
    void explicitAuthorizationOnlyAndAccountIsolation() throws Exception {
        assertFalse(settings(get(SETTINGS), null, 200).path("authorized").asBoolean());
        var tags = List.of("历史文化");
        for (var invalid : List.of(false, "true", 1)) {
            settings(post(SETTINGS), Map.of("consent", invalid, "tags", tags), 400);
        }
        settings(post(SETTINGS), Map.of("tags", tags), 400);
        settings(post(SETTINGS), Map.of("consent", true, "tags", tags, "userId", owner), 400);
        for (var invalid : List.of(List.of(), List.of("邮箱和电话"), List.of("自然风光", "自然风光"))) {
            settings(post(SETTINGS), Map.of("consent", true, "tags", invalid), 400);
        }
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM travel_preference", Integer.class));
        var initial = Map.of("consent", true, "tags", tags);
        var saved = settings(post(SETTINGS), initial, 200);
        assertEquals(saved, settings(get(SETTINGS), null, 200));
        settings(post(SETTINGS), initial, 409);
        var change = Map.of("revision", saved.get("revision").textValue(), "tags", List.of("美食探索"));
        login(owner + 1);
        assertFalse(settings(get(SETTINGS).param("userId", Long.toString(owner)), null, 200).get("authorized").asBoolean());
        settings(put(SETTINGS), change, 409);
        settings(delete(SETTINGS), null, 200);
        assertTrue(run("按我的偏好推荐景点", "complete").contains("请补充"));
        login(owner);
        assertEquals(saved, settings(get(SETTINGS), null, 200));
        var edited = settings(put(SETTINGS), change, 200);
        settings(put(SETTINGS), change, 409);
        assertEquals("美食探索", edited.at("/tags/0").textValue());
        var reply = submit("按我的偏好推荐景点", "", List.of());
        assertTrue(finish(reply, "complete").contains("合成小吃街"));
        assertEquals("按我的偏好推荐景点", conversations.getConversationById(
                Long.valueOf(reply.session()), owner).get(0).getContent());
        assertTrue(run("这次只去自然景点，不按我的偏好推荐", "complete").contains("湖畔"));
        assertEquals(edited, settings(get(SETTINGS), null, 200));
        var cleared = settings(put(SETTINGS), Map.of("revision", edited.get("revision").textValue(), "tags", List.of()), 200);
        assertTrue(cleared.path("authorized").asBoolean());
        assertTrue(cleared.get("tags").isEmpty());
        assertTrue(run("按我的偏好推荐景点", "complete").contains("请补充"));
        var restore = Map.of("revision", cleared.get("revision").textValue(), "tags", tags);
        var latest = settings(put(SETTINGS), restore, 200);
        assertTrue(run("按我的偏好推荐景点", "complete").contains("合成展馆"));
        settings(delete(SETTINGS), null, 200);
        settings(delete(SETTINGS), null, 200);
        settings(put(SETTINGS), Map.of("revision", latest.get("revision").textValue(), "tags", tags), 409);
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM travel_preference", Integer.class));
        assertTrue(finish(submit("普通旅行问题", reply.session(), List.of()), "complete").contains("普通回答"));
        assertTrue(run("按我的偏好推荐景点", "complete").contains("请补充"));
    }

    private void checkPlanPreferences(com.fasterxml.jackson.databind.node.ObjectNode body) throws Exception {
        var saved = settings(post(SETTINGS), Map.of("consent", true, "tags", List.of("休闲度假")), 200);
        var version = saved.get("revision").textValue();
        var empty = body.deepCopy();
        empty.putArray("preferences");
        String header = "X-Preference-Revision";
        for (var input : List.of(empty, body)) {
            var response = mvc.perform(post("/agent/plan").header(header, version)
                    .contentType(MediaType.APPLICATION_JSON).content(input.toString()))
                    .andExpect(status().isOk()).andReturn().getResponse();
            String task = json.readTree(response.getContentAsByteArray()).get("data").asText();
            var trip = plans.findByTaskId(task, owner);
            assertNotNull(trip, tasks.getReplayState(task).failureMessage());
            assertEquals(input == empty ? List.of("休闲度假") : List.of("历史文化", "自然风光"),
                    trip.getPlanning().preferences());
            assertEquals(List.of("午后展馆"), trip.getPlanning().constraints().mustVisit());
        }
        assertEquals(saved, settings(get(SETTINGS), null, 200));
        settings(delete(SETTINGS), null, 200);
        var stale = mvc.perform(post("/agent/plan").header(header, version).contentType(MediaType.APPLICATION_JSON)
                .content(empty.toString())).andReturn().getResponse();
        assertNotEquals(0, json.readTree(stale.getContentAsByteArray()).get("code").intValue());
    }

    private void planAndAdjust() throws Exception {
        var fixture = Path.of("src/test/resources/m0");
        var stops = new ArrayList<>(List.of(json.treeToValue(json.readTree(Files.readString(
                fixture.resolve("candidates.json"))).get("attractions"),AttractionInfoVO[].class)));
        stops.get(2).setPosition(new Double[]{120.155,30.25});
        var pm = new AttractionInfoVO();
        pm.setId("15");
        pm.setName("午后展馆");
        pm.setOpenTime("13:00-17:00");
        pm.setPrice(50d);
        pm.setPosition(new Double[]{120.17,30.25});
        stops.add(pm);
        var indoor = new AttractionInfoVO();
        indoor.setId("16");
        indoor.setName("丝绸博物馆");
        indoor.setOpenTime("09:00-12:00 14:00-17:00");
        indoor.setPrice(10d);
        indoor.setPosition(new Double[]{120.16,30.25});
        stops.add(indoor);
        when(attractions.queryAttractionByCity("杭州")).thenReturn(stops);
        var body = (com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(Files.readString(fixture.resolve("request.json")));
        body.put("budget",2450);
        body.putObject("constraints").put("continuousStay",true).putArray("mustVisit").add("午后展馆");
        checkPlanPreferences(body);
        engine("http://127.0.0.1:1");
        assertTrue(run("聊天不可用","failed").contains("回复中断"));
        engine(url);
        var response = mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        taskId = json.readTree(response.getContentAsByteArray()).path("data").asText();
        var first = plans.findByTaskId(taskId,owner);
        assertNotNull(first,tasks.getReplayState(taskId).failureMessage());
        assertEquals("python-v2", first.getPlanning().workflow());
        tripId = first.getPlanId();
        assertEquals("双人间",first.getDailySchedules().get(0).getRecommendHotels().get(0).getRoomType());
        Files.writeString(Path.of("target/m4-original.json"),json.writeValueAsString(first));
        assertTrue(finish(tripChat("第二天几点出发",List.of()),"complete").contains("九点"));
        var locked = finish(tripChat("第二天下雨，只换上午的室外景点",List.of("13")),"complete");
        assertTrue(locked.contains("锁定") && !locked.contains("tripProposal"),locked);
        var rejected = proposal();
        assertEquals("REJECTED",decision(rejected,"reject",1,200).path("status").asText());
        decision(rejected,"confirm",1,409);
        var stale = proposal();
        accepted = proposal();
        assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM plan_version",Integer.class));
        assertEquals(first,plans.findByTaskId(taskId,owner));
        login(owner+1);
        decision(accepted,"confirm",1,404);
        assertThrows(ResourceNotFoundException.class, () -> plans.queryPlanResult(Long.valueOf(tripId),owner+1));
        login(owner);
        for (String flag : List.of("false","1","null","\"true\"")) {
            mvc.perform(post("/agent/plan/"+tripId+"/proposals/"+accepted+"/confirm").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"baseVersion\":1,\"confirmed\":"+flag+"}")).andExpect(status().isBadRequest());
        }
        sql.execute("CREATE TRIGGER fail_update BEFORE UPDATE ON plan_proposal FOR EACH ROW SIGNAL SQLSTATE '45000'");
        try {
            assertThrows(jakarta.servlet.ServletException.class, () -> decision(accepted,"confirm",1,200));
            assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM plan_version",Integer.class));
        } finally { sql.execute("DROP TRIGGER fail_update"); }
        // 独立确认不依赖 Python 或订单工具开关。
        engine("http://127.0.0.1:1");
        setField(tools, "orderToolsEnabled", false);
        var pool = Executors.newFixedThreadPool(20);
        try {
            var barrier = new CyclicBarrier(20);
            List<Future<JsonNode>> results = new ArrayList<>();
            for (int i=0;i<20;i++) results.add(pool.submit(() -> {
                login(owner);
                try { barrier.await(10,TimeUnit.SECONDS); return decision(accepted,"confirm",1,200); }
                finally { logout(); }
            }));
            for (var result : results) assertEquals(2,result.get(30,TimeUnit.SECONDS).path("version").asInt());
        } finally { pool.shutdownNow(); }
        var repeated = decision(accepted,"confirm",1,200);
        Files.writeString(Path.of("target/m4-confirm.json"),repeated.toString());
        assertEquals(2,repeated.path("version").asInt());
        assertEquals(1,sql.queryForObject("SELECT COUNT(*) FROM plan_version",Integer.class));
        decision(stale,"confirm",1,409);
        setField(tools, "orderToolsEnabled", true);
        engine(url);
        verifyPlanReplay(body.toString());
        mvc.perform(get("/agent/plan/"+tripId)).andExpect(jsonPath("$.data.version").value(2))
                .andExpect(jsonPath("$.data.dailySchedules[1].activities[0].id").value("16"));
        var latest = plans.findByTaskId(taskId,owner);
        assertEquals(2,latest.getVersion());
        for (int index : List.of(0,2)) assertEquals(first.getDailySchedules().get(index),latest.getDailySchedules().get(index));
        assertTrue(plans.getPlanContentById(Long.valueOf(tripId),owner,"几点").contains("丝绸博物馆"));
        assertTrue(finish(tripChat("第二天几点出发",List.of()),"complete").contains("上午参观丝绸博物馆"));
    }

    private String replayPlan(String id, String cursor) throws Exception {
        return mvc.perform(get("/agent/progress/" + id).header("Last-Event-ID", cursor)
                        .accept(MediaType.TEXT_EVENT_STREAM)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void assertRetained(String key) {
        long seconds = redis.getExpire(key, TimeUnit.SECONDS);
        assertTrue(seconds > 6600 && seconds <= 7200, "保留时间异常 " + seconds);
    }

    private void verifyPlanReplay(String request) throws Exception {
        String original = replayPlan(taskId, "0");
        assertTrue(original.contains("event:complete") && original.contains("id:5\n"));
        try {
            var response = mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON)
                            .content(request))
                    .andExpect(status().isOk()).andReturn().getResponse();
            String next = json.readTree(response.getContentAsByteArray()).get("data").asText();
            assertEquals("python-v2", tasks.getTask(next).getWorkflowVersion());
            assertTrue(replayPlan(next, "0").contains("event:complete"));
            assertEquals("python-v2", plans.findByTaskId(next, owner).getPlanning().workflow());
            assertEquals(original.substring(original.indexOf("id:5\n")), replayPlan(taskId, "4"));
            assertRetained("task:plan:" + taskId);
            assertEquals("python-v2", tasks.getTask(taskId).getWorkflowVersion());
            mvc.perform(get("/agent/plan/task/" + taskId)).andExpect(jsonPath("$.data.version").value(2));
            assertTrue(run("核对行程", "complete").contains("仍由内部聊天回复"));
            setField(tools, "orderToolsEnabled", false);
            int before = sql.queryForObject("SELECT COUNT(*) FROM hotel_booking_request", Integer.class);
            String disabled = run("订单工具已停用", "failed");
            assertFalse(disabled.contains("bookingDraft"));
            assertEquals(before, sql.queryForObject("SELECT COUNT(*) FROM hotel_booking_request", Integer.class));
        } finally {
            setField(tools, "orderToolsEnabled", true);
        }
    }

    @Test
    void quoteThenExplicitConfirmation() throws Exception {
        planAndAdjust();
        var reply = submit("直接下单并付款", "", List.of());
        String events = finish(reply, "complete");
        assertTrue(events.contains("请核对报价"), events);
        assertTrue(events.contains("QUOTE") && events.contains("RUNNING") && events.contains("DONE"));
        assertFalse(events.contains("prepareHotelBooking") || events.contains("toolCallId") || events.contains("grant"));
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
        // 独立确认不依赖 Python 或订单工具开关。
        engine("http://127.0.0.1:1");
        setField(tools, "orderToolsEnabled", false);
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
        setField(tools, "orderToolsEnabled", true);
        engine(url);
        assertTrue(run("订单","complete").contains("没有该订单"));
        login(owner);
        assertEquals("123",confirm(id));
        assertEquals(1,sql.queryForObject("SELECT COUNT(*) FROM hotel_order",Integer.class));
        assertEquals(2,sql.queryForObject("SELECT COUNT(*) FROM room_daily_stock WHERE available_stock=39",Integer.class));
        var order = sql.queryForMap("SELECT * FROM hotel_order");
        var undo = decision(accepted,"undo",2,200);
        Files.writeString(Path.of("target/m4-undo.json"),undo.toString());
        assertEquals("13",undo.at("/plan/dailySchedules/1/activities/0/id").asText());
        assertEquals(undo,decision(accepted,"undo",2,200));
        var restored = plans.findByTaskId(taskId,owner);
        assertEquals(3,restored.getVersion());
        assertEquals(2,sql.queryForObject("SELECT COUNT(*) FROM plan_version",Integer.class));
        // 两个终端基于同一版本确认不同提案，只有一个能写入。
        var competing = List.of(proposal(),proposal());
        var clients = Executors.newFixedThreadPool(2);
        try {
            var gate = new CyclicBarrier(2);
            var outcomes = competing.stream().map(proposalId -> clients.submit(() -> {
                login(owner);
                try {
                    gate.await(10,TimeUnit.SECONDS);
                    return mvc.perform(post("/agent/plan/"+tripId+"/proposals/"+proposalId+"/confirm")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true,\"baseVersion\":3}"))
                            .andReturn().getResponse().getStatus();
                } finally { logout(); }
            })).toList();
            var results = List.of(outcomes.get(0).get(15,TimeUnit.SECONDS),outcomes.get(1).get(15,TimeUnit.SECONDS));
            assertEquals(Set.of(200,409),Set.copyOf(results));
            assertEquals(4,plans.findByTaskId(taskId,owner).getVersion());
            assertEquals(5,decision(competing.get(results.indexOf(200)),"undo",4,200).path("version").asInt());
        } finally { clients.shutdownNow(); }
        restored.setVersion(5);
        assertEquals(restored,plans.findByTaskId(taskId,owner));
        assertEquals(4,sql.queryForObject("SELECT COUNT(*) FROM plan_version",Integer.class));
        assertEquals(order,sql.queryForMap("SELECT * FROM hotel_order"));
        assertEquals(2,sql.queryForObject("SELECT COUNT(*) FROM room_daily_stock WHERE available_stock=39",Integer.class));
        String compatibleJar = System.getenv("CHUFALA_TEST_M6_JAR");
        if (compatibleJar != null && !compatibleJar.isBlank()) {
            settings(post(SETTINGS), Map.of("consent", true, "tags", List.of("休闲度假")), 200);
            // 在同一隔离库上用旧包的业务类读取新记录，并接手一条仅需对账的旧任务。
            var key = "task:plan:" + taskId;
            redis.opsForHash().putAll(key, Map.of("engine","java", "workflowVersion","java-v1",
                    "workerId","expired", "status","PROCESSING", "step","Save", "saving","1"));
            redis.opsForZSet().add("plan:active", taskId, 0);
            var before = redis.opsForHash().entries(key);
            assertFalse(tasks.reclaim(taskId));
            assertEquals(before, redis.opsForHash().entries(key));
            var probe = new ProcessBuilder("java", "-Dloader.path=target/test-classes",
                    "-Dloader.main=com.hope.chufala.M6Readback", "-cp", compatibleJar,
                    "org.springframework.boot.loader.launch.PropertiesLauncher",
                    db, Long.toString(owner), taskId, reply.session())
                    .redirectErrorStream(true).redirectOutput(new java.io.File("target/m6-readback.log")).start();
            try {
                assertTrue(probe.waitFor(45,TimeUnit.SECONDS));
                assertEquals(0,probe.exitValue());
            } finally {
                if (probe.isAlive()) probe.destroyForcibly();
                settings(delete(SETTINGS), null, 200);
            }
            assertEquals(TaskStatus.COMPLETED, tasks.getTask(taskId).getStatus());
            assertEquals(2,tasks.getTask(taskId).getAttempt());
        }
        redis.delete("task:plan:" + taskId);
        mvc.perform(get("/agent/plan/task/" + taskId)).andExpect(jsonPath("$.data.version").value(5));
        redis.delete("chat:events:" + reply.id());
        mvc.perform(get(reply.path()).header("Last-Event-ID","1").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound());
        var saved = mvc.perform(get("/agent/chat/" + reply.session())).andReturn().getResponse();
        assertEquals("123",json.readTree(saved.getContentAsByteArray()).at("/data/1/drafts/0/orderId").asText());
    }

    /** 仅在显式 --knowledge 回放时读取核验样本。Java 不接收 Milvus 地址或令牌。 */
    @TestFactory
    List<DynamicTest> reviewedKnowledge() throws Exception {
        String path = System.getenv("CHUFALA_TEST_REVIEWED_CASES");
        if (path == null) return List.of();
        var cases = json.readTree(Files.readAllBytes(Path.of(path)));
        assertTrue(cases.isArray() && cases.size() > 1);
        var checks = new ArrayList<DynamicTest>();
        for (var sample : cases) {
            int id = sample.required("id").asInt();
            checks.add(DynamicTest.dynamicTest("reviewed-" + id, () -> {
                var reply = submit(sample.required("question").asText(), "", List.of());
                String events = finish(reply, "complete");
                assertEquals(1, events.lines().filter("event:complete"::equals).count());
                var saved = conversations.getConversationById(Long.valueOf(reply.session()), owner);
                assertEquals("COMPLETED", saved.get(1).getGenerationStatus());
                assertEquals(sample.required("answer").asText(), saved.get(1).getContent());
                if (id > 0) {
                    assertTrue(events.contains("编号 " + id + "）"));
                    assertTrue(ChatContext.from(saved, "").history().isEmpty());
                } else {
                    assertFalse(events.contains("资料来源"));
                }
                var replay = mvc.perform(get(reply.path()).header("Last-Event-ID", "1"))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertEquals(events.substring(events.indexOf("id:2\n")), replay);
            }));
        }
        return checks;
    }

    @TestFactory
    List<DynamicTest> deepSeekPreview() {
        if (!"1".equals(System.getenv("CHUFALA_TEST_DEEPSEEK_PREVIEW"))) return List.of();
        return List.of(DynamicTest.dynamicTest("DeepSeek streaming summaries", this::capturePreview));
    }

    private void capturePreview() throws Exception {
        String question = "我想带爸妈去苏州玩一天，老人不能爬坡。请先按城市查询苏州景点和天气预报，"
                + "再结合预报选两处，安排一条轻松的路线。百字以内，不配图。";
        var rows = new ArrayList<AttractionInfoVO>();
        for (var name : List.of("拙政园", "苏州博物馆", "平江路", "虎丘", "留园", "山塘街")) {
            var row = new AttractionInfoVO();
            row.setId(String.valueOf(rows.size() + 1));
            row.setName(name);
            rows.add(row);
        }
        when(attractions.queryAttractionByCity("苏州")).thenReturn(rows);
        when(users.isVipUser(owner)).thenReturn(true);
        long start = System.nanoTime();
        var res = mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("message", question, "model", "deepseek"))))
                .andExpect(status().isOk()).andReturn().getResponse();
        var reply = new Reply(res.getHeader("X-Message-Id"), res.getHeader("X-Conversation-Id"), res);
        var frames = new ArrayList<Map<String, Object>>();
        int seen = 0;
        for (int i = 0; i < 2400; i++) {
            streams.deliverPendingEvents();
            String events = reply.events();
            if (events.length() > seen) {
                frames.add(Map.of("ms", (System.nanoTime() - start) / 1_000_000, "sse", events.substring(seen)));
                seen = events.length();
            }
            if (events.contains("event:complete") || events.contains("event:failed")) break;
            Thread.sleep(35);
        }
        assertTrue(reply.events().contains("event:complete"));
        assertFalse(reply.events().contains("reasoning_content"));
        var answer = conversations.getConversationById(Long.valueOf(reply.session()), owner).get(1);
        Files.writeString(Path.of("target/deepseek-preview.json"), json.writeValueAsString(Map.of(
                "question", question, "messageId", reply.id(), "conversationId", reply.session(),
                "frames", frames, "content", answer.getContent(), "progress", answer.getProgress())));
        var steps = answer.getProgress().steps();
        assertTrue(steps.stream().anyMatch(step -> step.kind() == ChatProgress.Kind.ATTRACTIONS
                && step.detail() != null && step.detail().items().contains("拙政园")));
        assertTrue(steps.stream().anyMatch(step -> step.kind() == ChatProgress.Kind.WEATHER
                && step.detail() != null && step.detail().items().get(0).contains("合成晴")));
        assertTrue(steps.stream().filter(step -> step.summary() != null).count() >= 2);
    }

    @Test
    void thinkingIsSeparateFromAnswerAndReplaysWithTools() throws Exception {
        when(users.isVipUser(owner)).thenReturn(true);
        Reply reply;
        try {
            var res = mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"message\":\"苏州四月一日天气适合步行吗？\",\"model\":\"deepseek\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            reply = new Reply(res.getHeader("X-Message-Id"), res.getHeader("X-Conversation-Id"), res);
        } finally {
            when(users.isVipUser(owner)).thenReturn(false);
        }
        var events = finish(reply, "complete");
        assertFalse(events.contains("private-example") || events.contains("reasoning_content"));
        assertTrue(events.indexOf("THINKING") < events.indexOf("WEATHER"));
        assertTrue(events.indexOf("TRANSIT") < events.indexOf("event:delta"));
        var replay = mvc.perform(get(reply.path()).header("Last-Event-ID", "2"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(events.substring(events.indexOf("id:3\n")), replay);
        var messages = conversations.getConversationById(Long.valueOf(reply.session()), owner);
        var answer = messages.get(1);
        assertTrue(answer.getContent().startsWith("合成晴，适合步行。"));
        assertFalse(ChatContext.from(messages, "").toString().contains("private-example"));
        var steps = answer.getProgress().steps();
        assertEquals(List.of("THINKING", "WEATHER", "THINKING"),
                steps.stream().map(step -> step.kind().name()).toList());
        assertTrue(steps.stream().allMatch(step -> step.state().name().equals("DONE")));
        assertEquals("[WEATHER]", steps.get(0).topics().toString());
        assertNull(steps.get(0).detail());
        assertEquals("苏州", steps.get(1).detail().subject());
        assertEquals(List.of("4月1日 合成晴 15～20℃"), steps.get(1).detail().items());
        assertEquals("[TRANSIT, ROUTE]", steps.get(2).topics().toString());
        assertEquals("步行时间较长，雨天要留出避雨的余地。", steps.get(0).summary());
        assertEquals("若天气晴朗，沿河走也要注意防晒。", steps.get(2).summary());
        assertTrue(events.contains("步行时间较长，\\\""));
        assertTrue(events.contains("若天气晴朗，\\\""));
        assertFalse(ChatContext.from(messages, "").toString().contains("沿河走"));
        assertFalse(answer.getContent().contains("沿河走"));
        assertTrue(steps.get(2).elapsedMs() >= 0);
        assertTrue(streams.recentProgress(owner + 1, Long.valueOf(reply.session()), List.of(reply.id())).isEmpty());
        var rejected = run("非法思考摘要", "failed");
        assertFalse(rejected.contains("private-example") || rejected.contains("event:progress"));
    }

    @Test
    void sourcesAndLiveLookupsAreSeparate() throws Exception {
        if ("1".equals(System.getenv("CHUFALA_TEST_KNOWLEDGE_OFF"))) {
            var disabled = run("查资料 杭州云舟馆建筑特色", "complete");
            assertTrue(disabled.contains("没有找到可靠"));
            assertFalse(disabled.contains("event:progress"));
        } else {
            verifyCitation();
        }
        var forecast = run("苏州四月一日天气", "complete");
        assertTrue(forecast.contains("合成晴") && forecast.contains("WEATHER") && forecast.contains("DONE"));
        var missing = run("苏州今天天气", "complete");
        assertTrue(missing.contains("无法核实") && !missing.contains("event:progress"));
        assertTrue(run("房价和库存", "complete").contains("300元"));
    }

    private void verifyCitation() throws Exception {
        var reply = submit("查资料 杭州云舟馆建筑特色", "", List.of());
        String events = finish(reply, "complete");
        assertTrue(events.contains("编号 6") && events.contains("船形木梁"), events);
        assertEquals(2, events.lines().filter("event:progress"::equals).count());
        assertTrue(events.indexOf("RUNNING") < events.indexOf("DONE") && events.indexOf("DONE") < events.indexOf("event:delta"));
        var replay = mvc.perform(get(reply.path()).header("Last-Event-ID", "1"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(events.substring(events.indexOf("id:2\n")), replay);
        Files.writeString(Path.of("target/m5-source.sse"), events);
        var saved = conversations.getConversationById(Long.valueOf(reply.session()), owner);
        assertTrue(saved.get(1).getContent().contains("有效期"));
        var progress = saved.get(1).getProgress();
        assertEquals(reply.id(), progress.messageId());
        assertEquals(reply.session(), progress.conversationId());
        assertEquals(1, progress.steps().size());
        assertEquals("KNOWLEDGE", progress.steps().get(0).kind().name());
        assertEquals("DONE", progress.steps().get(0).state().name());
        assertEquals("云舟馆建筑特色", progress.steps().get(0).detail().subject());
        assertEquals(List.of("合成展馆导览第六页"), progress.steps().get(0).detail().items());
        assertTrue(streams.recentProgress(owner+1, Long.valueOf(reply.session()), List.of(reply.id())).isEmpty());
        assertTrue(streams.recentProgress(owner, 0L, List.of(reply.id())).isEmpty());
        assertRetained("chat:stream:" + reply.id());
        assertTrue(ChatContext.from(saved, "").history().isEmpty());
        login(owner + 1);
        mvc.perform(get(reply.path()).accept(MediaType.TEXT_EVENT_STREAM)).andExpect(status().isNotFound());
        login(owner);
        streams.forget(reply.id());
        assertNull(conversations.getConversationById(Long.valueOf(reply.session()), owner).get(1).getProgress());
        var timeout = run("杭州石砚园参观礼仪", "complete");
        assertTrue(timeout.contains("没有找到可靠") && timeout.contains("UNAVAILABLE"));
        var empty = run("杭州云舟馆无障碍设施", "complete");
        assertTrue(empty.contains("没有找到可靠") && empty.contains("EMPTY"));
    }

    @Test
    void contextAcrossFailuresAndRestart() throws Exception {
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
        var tail = mvc.perform(get(paused.path()).header("Last-Event-ID", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(paused.events().substring(paused.events().indexOf("id:2\n")), tail);
        assertRetained("chat:stream:" + paused.id());
        assertRetained("chat:events:" + paused.id());
        engine(url);
        Files.writeString(Path.of("target/m3-cancelled.sse"),paused.events());
        assertTrue(finish(submit("追问",session,List.of()),"complete").contains("追问成功"));
        engine("http://127.0.0.1:1");
        assertTrue(finish(submit("断开",session,List.of()),"failed").contains("回复中断"));
        engine(url);
        assertTrue(finish(submit("恢复",session,List.of()),"complete").contains("继续"));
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
        var reply = submit("图片", "", ids);
        assertTrue(finish(reply, "complete").contains("三张图片"));
        var rows = conversations.getConversationById(Long.valueOf(reply.session()), owner);
        assertEquals(3, sql.queryForObject("SELECT COUNT(*) FROM attachment WHERE message_id=?",
                Integer.class, rows.get(0).getId()));
        assertNull(rows.get(0).getPhotos());
        assertNull(rows.get(1).getPhotos());
    }

    @Test
    void protocolAndToolFaults() throws Exception {
        login(owner+1);
        assertTrue(run("第二账号","complete").contains("已连接"));
        login(owner);
        when(users.isVipUser(owner)).thenReturn(true);
        var vip = mvc.perform(post("/agent/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"会员问答\",\"model\":\"deepseek\"}")).andExpect(status().isOk())
                .andReturn().getResponse();
        assertTrue(finish(new Reply(vip.getHeader("X-Message-Id"),vip.getHeader("X-Conversation-Id"),vip),
                "complete").contains("会员回复"));
        when(users.isVipUser(owner)).thenReturn(false);
        var toolError = run("工具故障","complete");
        assertTrue(toolError.contains("查询不可用") && toolError.contains("UNAVAILABLE"));
        assertFalse(run("空白完成", "failed").contains("event:complete"));
        assertTrue(run("工具后空完成", "failed").contains("甲"));
        var rejected = run("天气工具多余参数", "complete");
        assertTrue(rejected.contains("无法核实"));
        assertFalse(rejected.contains("和风天气"));
        assertFalse(rejected.contains("event:progress"));
        assertEquals(1,run("重复","complete").lines().filter("event:delta"::equals).count());
        for (var name : List.of("越权","乱序","伪造","过期批次","超长","伪卡","禁止重试","缺终态","错误类型","未知工具")) {
            String failed = run(name,"failed");
            assertEquals(name.equals("禁止重试") || name.equals("缺终态"),failed.contains("甲"),name);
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
