package com.hope.chufala.infra.budget;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.agent.*;
import com.hope.chufala.agent.node.*;
import com.hope.chufala.agent.tool.QWeatherClient;
import com.hope.chufala.common.exception.GlobalExceptionHandler;
import com.hope.chufala.config.WebConfig;
import com.hope.chufala.controller.AgentController;
import com.hope.chufala.controller.InteractivePlanController;
import com.hope.chufala.infra.budget.PlanWorkers.Lease;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.interceptor.LoginInterceptor;
import com.hope.chufala.mapper.*;
import com.hope.chufala.model.dto.budget.BudgetContract.Step;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import com.hope.chufala.security.JwtTokenService;
import com.hope.chufala.service.*;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 只由 tests/budget_replay.py 显式启动。真实 MVC、JWT、事务及三种隔离存储，模型与天气为合成输入。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class BudgetWorkflowReplayIT {
    @EnableWebMvc
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Web {}

    static class Wire extends BudgetGraphClient {
        final AtomicReference<Step> drop = new AtomicReference<>();
        final AtomicInteger inspected = new AtomicInteger();
        final Map<String,Integer> writes = new ConcurrentHashMap<>();
        volatile CountDownLatch release, arrived;
        volatile boolean pauseSelection, beforeWrite;
        volatile boolean missingParent;
        final AtomicBoolean rejectSelection = new AtomicBoolean();

        private void pause() throws InterruptedException {
            var latch = release;
            arrived.countDown();
            assertTrue(latch.await(45, TimeUnit.SECONDS));
        }

        @Override OperationResult execute(Lease l, Object request) throws IOException, InterruptedException {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if (l.operation().stepId() == Step.PlanItinerary && rejectSelection.compareAndSet(true,false))
                throw new ServiceUnavailable();
            boolean hold = arrived != null && (pauseSelection ? l.operation().stepId() == Step.PlanItinerary
                    : request instanceof ResumeRequest);
            if (hold && beforeWrite) {
                pause();
                throw new IOException("持有者在派发前退出");
            }
            assertEquals(1, writes.merge(l.operation().operationId(), 1, Integer::sum));
            var result = super.execute(l, request);
            if (drop.compareAndSet(l.operation().stepId(), null)) throw new IOException("响应丢失");
            if (hold) pause();
            return result;
        }

        @Override Inspection inspect(Lease l) throws IOException, InterruptedException {
            inspected.incrementAndGet();
            if (missingParent && l.operation().stepId() == Step.FetchCandidates)
                return new Inspection(InspectionStatus.NOT_FOUND,l.operation(),null,null);
            return super.inspect(l);
        }
    }

    private static final String API = "/agent/interactive-plans";
    private final String database = "budget_flow_" + id().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final Map<String,Object> settings = new ConcurrentHashMap<>();
    private final int port = Integer.parseInt(System.getenv("CHUFALA_TEST_GRAPH_PORT"));
    private final Path tmp = Path.of(System.getenv("CHUFALA_TEST_GRAPH_TMP"));
    private final GenericWebApplicationContext ctx = new GenericWebApplicationContext();
    private JdbcTemplate admin, sql;
    private LettuceConnectionFactory factory;
    private MockMvc mvc;
    private long user = 910000;
    private String auth, other;
    private Wire wire;
    private int calls;
    private final AtomicBoolean loseCommit = new AtomicBoolean();

    @BeforeAll void setup() throws Exception {
        String url = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT")) + "/";
        String password = Objects.requireNonNull(System.getenv("CHUFALA_TEST_MYSQL_PASSWORD"));
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "root", password));
        admin.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4");
        var source = new DriverManagerDataSource(url + database, "root", password);
        sql = new JdbcTemplate(source);
        String schema = Files.readString(Path.of("../db/chufala_db.sql"));
        for (String name : List.of("plan_history", "plan_version", "plan_proposal", "travel_preference",
                "attraction", "attraction_image", "room", "hotel", "hotel_image", "hotel_order", "room_daily_stock")) {
            int start = schema.indexOf("CREATE TABLE `" + name + "`");
            if (start < 0) start = schema.indexOf("CREATE TABLE " + name + " (");
            sql.execute(schema.substring(start, schema.indexOf(';', start)));
        }
        for (String ddl : Files.readString(Path.of("../db/migration/20261226_plan_run.sql")).split(";"))
            if (!ddl.isBlank()) sql.execute(ddl);
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        var fb = new MybatisSqlSessionFactoryBean();
        fb.setDataSource(source);
        var session = new SqlSessionTemplate(Objects.requireNonNull(fb.getObject()));
        ctx.setServletContext(new MockServletContext());
        settings.putAll(Map.of("ai.budget.admission-enabled","true", "ai.budget.graph-resume-enabled","true",
                "ai.budget.graph-rollout","allowlist", "ai.internal.token","test-only",
                "ai.internal.url","http://127.0.0.1:" + port,
                "jwt.access-token-secret", id() + id(), "jwt.refresh-token-secret", id() + id()));
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("local", settings));
        var beans = ctx.getBeanFactory();
        for (Class<?> type : List.of(PlanRunMapper.class, BudgetRoomMapper.class, TravelPreferenceMapper.class,
                PlanHistoryMapper.class, AttractionMapper.class, HotelMapper.class)) {
            session.getConfiguration().addMapper(type);
            beans.registerSingleton(type.getSimpleName(), session.getMapper(type));
        }
        beans.registerSingleton("transactionManager", new DataSourceTransactionManager(source) {
            @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                super.doCommit(status);
                String name = TransactionSynchronizationManager.getCurrentTransactionName();
                if (name != null && name.endsWith("PlanSaving.save") && loseCommit.compareAndSet(true,false))
                    throw new org.springframework.transaction.TransactionSystemException("模拟提交确认丢失");
            }
        });
        beans.registerSingleton("json", json);
        beans.registerSingleton("tasks", new RedisPlanTaskStore(redis, json));
        var places = mock(IAttractionService.class);
        when(places.queryAttractionByCity(any())).thenAnswer(call ->
                session.getMapper(AttractionMapper.class).selectAttractionByCity(call.getArgument(0)));
        beans.registerSingleton("places", places);
        for (Class<?> type : List.of(ChatService.class, ChatStreamManager.class, IAiService.class,
                IAiConversationService.class, PlanningService.class, QWeatherClient.class, IHotelService.class))
            beans.registerSingleton(type.getSimpleName(), mock(type));
        new AnnotatedBeanDefinitionReader(ctx).register(Web.class, WebConfig.class, GlobalExceptionHandler.class,
                LoginInterceptor.class, JwtTokenService.class, TravelPreferenceService.class, RunLedger.class,
                PlanCommands.class, PlanQueries.class, PlanWorkers.class, PlanAdmission.class, PlanRunScanner.class,
                PlanHistoryServiceImpl.class, TripEdits.class, TripAdjustments.class, PythonPlanClient.class,
                PythonEndpoints.class, ForecastService.class, BudgetProjection.class,
                Wire.class, BudgetRunner.class, PlanSaving.class, BudgetPolicy.class, BudgetScheduler.class,
                BudgetEvents.class, InteractivePlanController.class, AgentController.class);
        ctx.refresh();
        for (var type : List.of(PlanWorkers.class, PlanCommands.class, TripEdits.class, PlanSaving.class))
            assertTrue(AopUtils.isAopProxy(ctx.getBean(type)));
        wire = ctx.getBean(Wire.class);
        mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
    }

    @AfterAll void stop() {
        ctx.close();
        if (factory != null) factory.destroy();
        if (admin != null) admin.execute("DROP DATABASE IF EXISTS " + database);
    }

    private int count(String sqlText, Object... args) {
        return sql.queryForObject(sqlText, Integer.class, args);
    }

    private String login(long uid) {
        return "Bearer " + ctx.getBean(JwtTokenService.class).generateAccessToken(
                new HashMap<>(Map.of("userId", uid, "status", 1)));
    }

    private int calls() throws IOException { return Files.readAllLines(tmp.resolve("calls")).size(); }
    private void fault(String name) throws IOException { Files.writeString(tmp.resolve("fault-" + port), name); }

    @BeforeEach void fixtures() throws Exception {
        user += 10;
        auth = login(user);
        other = login(user + 1);
        settings.put("ai.budget.graph-users", Long.toString(user));
        settings.put("ai.budget.graph-rollout", "allowlist");
        settings.put("ai.budget.graph-resume-enabled", "true");
        fault("");
        calls = calls();
        seedTrips(sql);
    }

    public static void seedTrips(JdbcTemplate sql) {
        for (String table : List.of("attraction", "hotel", "room", "room_daily_stock")) sql.update("DELETE FROM " + table);
        sql.update("""
                INSERT INTO attraction(id,name,city,country,address,adult_ticket_price,child_ticket_price,location,
                longitude,latitude,open_time,tags) VALUES
                (101,'江南展馆','杭州','中国','江南',100,0,POINT(120.15,30.25),120.15,30.25,'09:00-17:00','文化场馆'),
                (102,'湖畔展馆','杭州','中国','湖畔',20,0,POINT(120.16,30.25),120.16,30.25,'09:00-17:00','文化场馆'),
                (103,'河畔展馆','杭州','中国','河畔',30,0,POINT(120.14,30.25),120.14,30.25,'10:00-17:00','文化场馆')
                """);
        sql.update("""
                INSERT INTO hotel(id,name,type,address,city,price,longitude,latitude,location,overall_rating) VALUES
                (201,'近湖旅店',1,'近湖','杭州',300,120.155,30.25,POINT(120.155,30.25),4.5),
                (202,'远湖旅店',1,'远湖','杭州',180,120.19,30.28,POINT(120.19,30.28),4.3)
                """);
        sql.update("""
                INSERT INTO room(id,hotel_id,name,price,status,bed,people,stock) VALUES
                (301,201,'标准间',300,1,'大床',2,8),(302,202,'标准间',180,1,'大床',2,8)
                """);
    }

    @AfterEach void noTrade() {
        assertEquals(0, count("SELECT COUNT(*) FROM hotel_order"));
    }

    private JsonNode send(MockHttpServletRequestBuilder request, String token, int status) throws Exception {
        if (token != null) request.header("Authorization", token);
        var response = mvc.perform(request.contentType("application/json")).andReturn().getResponse();
        var result = json.readTree(response.getContentAsByteArray());
        assertEquals(status, response.getStatus(), () -> "response=" + result);
        return result.get("data");
    }

    private ObjectNode form(double budget) throws IOException {
        var req = (ObjectNode) json.readTree(Path.of("src/test/resources/budget/contract/public.json")
                .toFile()).at("/create/body");
        ((ObjectNode) req.get("plan")).put("budget", BigDecimal.valueOf(budget));
        return req.put("requestId", id());
    }

    private String create(double budget) throws Exception {
        return send(post(API).content(json(form(budget))), auth, 202).get("taskId").asText();
    }

    private Snapshot await(String task, Status state) throws Exception {
        for (int i = 0; i < 240; i++) {
            var view = read(send(get(API + "/" + task), auth, 200).toString(), Snapshot.class);
            if (view.status() == state) return view;
            if (Set.of(FAILED, RECONCILING, CANCELLED, COMPLETED).contains(view.status()))
                fail("wanted " + state + " got " + view.status() + " at " + view.stage());
            Thread.sleep(60);
        }
        throw new AssertionError("等待超时 " + task.substring(0,8));
    }

    private int history(String task) {
        return count("SELECT COUNT(*) FROM plan_history WHERE task_id=?", task);
    }

    private Decision pick(Snapshot view, int i) {
        return new Decision(id(), view.interactionId(), view.draftVersion(), view.options().get(i).optionId(), true);
    }

    private JsonNode decide(String task, Decision decision, int status) throws Exception {
        return send(post(API + "/" + task + "/decisions").content(json(decision)), auth, status);
    }

    private Snapshot first(String task) throws Exception {
        var view = await(task, WAITING_CHOICE);
        assertEquals(111000, view.estimate().totalCents());
        assertEquals(1, view.draftVersion());
        assertEquals(0, history(task));
        var events = ctx.getBean(PlanQueries.class).replay(user, task, "0");
        assertEquals("choice_required", events.get(events.size() - 1).event());
        assertEquals(view, events.get(events.size() - 1).data());
        assertFalse(events.stream().anyMatch(e -> "complete".equals(e.event())));
        assertEquals(List.of(99000L, 97000L), view.options().stream().map(Option::estimatedCents).toList());
        return view;
    }

    private List<PlanEvent> events(String task, String cursor) throws Exception {
        var req = get(API + "/" + task + "/events").header("Authorization", auth).accept("text/event-stream");
        if (cursor != null) req.header("Last-Event-ID", cursor);
        var stream = mvc.perform(req).andReturn();
        assertNull(com.hope.chufala.common.util.ThreadLocalUtils.get());
        stream.getAsyncResult(20000);
        var response = mvc.perform(asyncDispatch(stream)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        var frames = new ArrayList<PlanEvent>();
        for (var frame : response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).split("\n\n")) {
            if (frame.startsWith(":")) continue;
            var lines = frame.lines().toList();
            assertEquals(3, lines.size());
            var data = read(lines.get(2).substring("data:".length()), Snapshot.class);
            assertEquals("id:" + data.eventSeq(), lines.get(0));
            assertEquals(task, data.taskId());
            frames.add(new PlanEvent(lines.get(1).substring("event:".length()), data));
        }
        return frames;
    }

    @Test void authenticatedStreamTailsReplaysAndStopsAtCurrentWait() throws Exception {
        String task = create(1000);
        String url = API + "/" + task + "/events";
        send(get(url).accept("text/event-stream"), null, 401);
        send(get(url).accept("text/event-stream"), other, 404);
        var initial = events(task, "0");
        var card = first(task);
        assertTrue(card.options().get(0).description().contains("2030-04-01 · 近湖旅店 换为 远湖旅店"));
        assertTrue(card.options().get(1).description().contains("江南展馆 换为 河畔展馆"));
        assertEquals(ctx.getBean(PlanQueries.class).replay(user, task, "0"), initial);
        for (String cursor : Arrays.asList(null, "bad", "0001", "9223372036854775808", card.eventSeq()))
            assertEquals(List.of(new PlanEvent("snapshot", card)), events(task, cursor));
        decide(task, pick(card, 1), 202);
        var tail = events(task, card.eventSeq());
        assertEquals(List.of("decision_accepted", "progress", "progress", "complete"),
                tail.stream().map(PlanEvent::event).toList());
        assertEquals(ctx.getBean(PlanQueries.class).replay(user, task, card.eventSeq()), tail);
        complete(task, 970);
    }

    private JsonNode complete(String task, int amount) throws Exception {
        var view = await(task, COMPLETED);
        assertEquals(1, history(task));
        var trip = send(get("/agent/plan/" + view.planId()), auth, 200);
        assertEquals("budget-lg-v1", trip.at("/planning/workflow").asText());
        assertEquals(1, trip.path("version").asInt());
        assertEquals(amount, trip.at("/budgetSummary/total").asDouble());
        var events = ctx.getBean(PlanQueries.class).replay(user, task, "0");
        assertEquals(events.size(), Integer.parseInt(view.eventSeq()));
        for (int i = 0; i < events.size(); i++) assertEquals(Integer.toString(i + 1), events.get(i).data().eventSeq());
        assertEquals(SAVING, events.get(events.size() - 2).data().status());
        assertEquals("complete", events.get(events.size() - 1).event());
        assertEquals(view, events.get(events.size() - 1).data());
        assertEquals(1, events.stream().filter(e -> "complete".equals(e.event())).count());
        assertEquals(view.draftVersion(), count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?", task));
        var op = sql.queryForMap("""
                SELECT current_operation_id,r.snapshot_digest,d.content_digest FROM plan_run r
                JOIN plan_run_draft d USING(task_id,draft_version) WHERE r.task_id=?
                """, task);
        System.out.println("P5b task=" + task.substring(0,8) + " op=" + op.get("current_operation_id").toString().substring(0,8)
                + " snapshot=" + op.get("snapshot_digest").toString().substring(0,12)
                + " draft=" + op.get("content_digest").toString().substring(0,12)
                + " d=" + view.draftVersion() + " event=" + view.eventSeq() + " amount=" + amount
                + " calls=" + (calls() - calls) + " sequence=" + events.stream().map(e ->
                        "progress".equals(e.event()) ? e.data().status().name() : e.event()).toList());
        return trip;
    }

    private JsonNode cancel(String task, String req, int status) throws Exception {
        return send(delete(API + "/" + task).header("Idempotency-Key", req), auth, status);
    }

    @Test void repriceRequiresNewConfirmation() throws Exception {
        var task = create(1000);
        var d1 = first(task);
        sql.update("UPDATE room SET price=180 WHERE id=301");
        var old = pick(d1, 1);
        var receipt = decide(task, old, 202);
        var d2 = await(task, WAITING_FINAL);
        assertEquals("price_changed", d2.reason().name());
        assertEquals(99000, d2.estimate().totalCents());
        assertEquals(111000, d2.refresh().previousTotalCents());
        assertEquals(0, d2.revisionCount());
        assertEquals(2, d2.draftVersion());
        assertNotEquals(d1.interactionId(), d2.interactionId());
        assertNull(d2.options().get(0).change());
        assertEquals(0, history(task));
        assertEquals(receipt, decide(task, old, 202));
        assertEquals("stale_draft", decide(task, pick(d1,0), 409).path("reason").asText());
        assertEquals(1, count("SELECT COUNT(*) FROM plan_run_interaction WHERE task_id=? AND status='INVALIDATED'", task));
        assertEquals(1, count("SELECT COUNT(*) FROM plan_run_operation WHERE task_id=? AND phase='INVALIDATED'", task));
        decide(task, pick(d2, 0), 202);
        var trip = complete(task, 990);
        assertEquals("101", trip.at("/dailySchedules/0/activities/0/id").asText());
        assertEquals("201", trip.at("/dailySchedules/0/recommendHotels/0/id").asText());
        assertEquals(180, trip.at("/dailySchedules/0/recommendHotels/0/price").asInt());
        assertEquals(2, count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(calls + 1, calls());
    }

    @Test void secondNightStockUnlocksCheaperRoomButTheNewCardCanStillBeCancelled() throws Exception {
        fault("three-days");
        sql.update("""
                INSERT INTO room(id,hotel_id,name,price,status,bed,people,stock)
                VALUES(303,201,'连住间',180,1,'大床',2,8)
                """);
        sql.update("INSERT INTO room_daily_stock VALUES(303,'2030-04-02',0)");
        var req = form(1600);
        ((ObjectNode) req.get("plan")).put("dayNum",3).put("checkOut","2030-04-03");
        var task = send(post(API).content(json(req)),auth,202).path("taskId").asText();
        var d1 = await(task,WAITING_CHOICE);
        assertEquals(175500, d1.estimate().totalCents());
        assertEquals(2, d1.estimate().roomNights());
        assertEquals(0, history(task));
        sql.update("UPDATE room_daily_stock SET available_stock=1 WHERE room_type_id=303 AND stay_date='2030-04-02'");
        decide(task,pick(d1,0),202);
        var d2 = await(task,WAITING_FINAL);
        assertEquals("price_changed", d2.reason().name());
        assertEquals(151500, d2.estimate().totalCents());
        assertEquals(2, d2.draftVersion());
        assertEquals(0, d2.revisionCount());
        assertNotEquals(d1.interactionId(), d2.interactionId());
        assertEquals(0, history(task));
        var request = id();
        assertEquals(cancel(task,request,200), cancel(task,request,200));
        var cancelled = await(task,CANCELLED);
        decide(task,pick(d2,0),409);
        var events = ctx.getBean(PlanQueries.class).replay(user, task, d1.eventSeq());
        assertEquals(List.of("decision_accepted", "progress", "progress", "progress", "choice_required", "cancelled"),
                events.stream().map(e -> e.event()).toList());
        assertEquals(cancelled, events.get(events.size() - 1).data());
        assertEquals(0, history(task));
        assertEquals(calls + 1, calls());
    }

    @Test void limitAndCancel() throws Exception {
        for (boolean yes : List.of(true, false)) {
            var task = create(800);
            decide(task, pick(first(task),0), 202);
            var d2 = await(task, WAITING_CHOICE);
            assertEquals(99000, d2.estimate().totalCents());
            decide(task, pick(d2,0), 202);
            var d3 = await(task, WAITING_FINAL);
            assertEquals(2, d3.revisionCount());
            assertEquals(85000, d3.estimate().totalCents());
            assertEquals("limit", d3.reason().name());
            assertEquals(0, history(task));
            assertEquals("invalid_option", decide(task, new Decision(id(), d3.interactionId(),3,
                    d2.options().get(0).optionId(), true),409).path("reason").asText());
            if (yes) {
                decide(task, pick(d3,0),202);
                complete(task,850);
                assertEquals(3, count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
            } else {
                String req = id();
                assertEquals(cancel(task,req,200), cancel(task,req,200));
                await(task, CANCELLED);
                assertEquals(0, history(task));
                decide(task,pick(d3,0),409);
            }
        }
        assertEquals(calls + 2, calls());
    }

    @Test void responseLossAndUnknownProvider() throws Exception {
        int before = wire.inspected.get();
        wire.drop.set(Step.PlanItinerary);
        var task = create(1000);
        var d1 = first(task);
        assertEquals(before + 1, wire.inspected.get());
        wire.drop.set(Step.Budget);
        decide(task, pick(d1,1),202);
        complete(task,970);
        assertEquals(before + 2, wire.inspected.get());
        assertEquals(calls + 1, calls());
        fault("lost");
        task = create(1000);
        var held = await(task, RECONCILING);
        assertEquals("PlanItinerary", held.stage());
        assertEquals("UNKNOWN", sql.queryForObject("""
                SELECT phase FROM plan_run_operation o JOIN plan_run r ON o.operation_id=r.current_operation_id
                WHERE r.task_id=?
                """, String.class,task));
        assertFalse(ctx.getBean(PlanRunScanner.class).runnable(512).contains(new PlanRunMapper.Key(user,task)));
        assertEquals(0, history(task));
        assertEquals(calls + 2, calls());
    }

    @Test void renewAndTakeOverBothSidesOfDispatch() throws Exception {
        for (int i = 0; i < 3; i++) {
            wire.release = new CountDownLatch(1);
            wire.arrived = new CountDownLatch(1);
            wire.pauseSelection = i < 2;
            wire.beforeWrite = i == 0;
            var task = create(1000);
            if (i == 2) decide(task,pick(first(task),1),202);
            var db = ctx.getBean(PlanRunMapper.class);
            try {
                assertTrue(wire.arrived.await(10,TimeUnit.SECONDS));
                var original = db.lock(user,task);
                if (i == 1) {
                    for (int j = 0; j < 100 && db.lock(user,task).leaseUntil <= original.leaseUntil; j++)
                        Thread.sleep(200);
                    assertTrue(db.lock(user,task).leaseUntil > original.leaseUntil);
                }
                var op = db.work(task,original.currentOperationId);
                if (i == 2) assertNotNull(db.evidence(op.id()));
                else assertNotNull(read(op.input(),StepTrail.Frozen.class).request());
                sql.update("UPDATE plan_run SET lease_until=1 WHERE task_id=?", task);
                wire.arrived = null;
                ctx.getBean(BudgetRunner.class).run(new PlanRunMapper.Key(user,task),"takeover",wire.binding());
                var result = read(db.result(task,op.id()),OperationResult.class);
                assertNotNull(result);
                assertEquals(original.epoch+1,result.operation().epoch());
                assertEquals(op.digest(),result.operation().inputDigest());
                assertEquals(1,wire.writes.get(op.id()));
            } finally {
                wire.arrived = null;
                wire.pauseSelection = wire.beforeWrite = false;
                wire.release.countDown();
            }
            if (i < 2) {
                first(task);
                cancel(task,id(),200);
            } else complete(task,970);
            assertEquals(calls + i + 1, calls());
        }
    }

    @Test void missingCheckedEvidenceCannotRepriceAnAlreadySentChoice() throws Exception {
        var task = create(1000);
        var choice = pick(first(task), 0);
        wire.release = new CountDownLatch(1);
        wire.arrived = new CountDownLatch(1);
        try {
            var op = decide(task, choice, 202).path("operationId").asText();
            assertTrue(wire.arrived.await(10, TimeUnit.SECONDS));
            wire.arrived = null;
            assertEquals(1, sql.update("UPDATE plan_run_operation SET checked_json=NULL WHERE operation_id=? AND checked_json IS NOT NULL", op));
            sql.update("UPDATE room SET price=180 WHERE id=301");
            sql.update("UPDATE plan_run SET lease_until=1 WHERE task_id=?", task);
            ctx.getBean(BudgetRunner.class).run(new PlanRunMapper.Key(user,task),"takeover",wire.binding());
            assertEquals(1, await(task, RECONCILING).draftVersion());
            assertEquals(1, wire.writes.get(op));
            assertEquals(0, history(task));
            assertEquals(calls + 1, calls());
        } finally {
            wire.arrived = null;
            wire.release.countDown();
        }
    }

    @Test void missingPredecessorQuarantinesNotFoundWithoutCallingProvider() throws Exception {
        wire.beforeWrite = wire.pauseSelection = wire.missingParent = true;
        wire.release = new CountDownLatch(1);
        wire.arrived = new CountDownLatch(1);
        var task = create(1000);
        try {
            assertTrue(wire.arrived.await(10,TimeUnit.SECONDS));
            sql.update("UPDATE plan_run SET lease_until=1 WHERE task_id=?",task);
            wire.arrived = null;
            ctx.getBean(BudgetRunner.class).run(new PlanRunMapper.Key(user,task),"recovery",wire.binding());
            await(task,RECONCILING);
            assertEquals(calls,calls());
            assertEquals(0,history(task));
        } finally {
            wire.arrived = null;
            wire.beforeWrite = wire.pauseSelection = wire.missingParent = false;
            wire.release.countDown();
        }
    }

    @Test void partialStayAndUnknownAttraction() throws Exception {
        fault("three-days");
        var req = form(2000);
        ((ObjectNode) req.get("plan")).put("dayNum",3).put("checkIn","2030-04-02").put("checkOut","2030-04-03");
        var task = send(post(API).content(json(req)),auth,202).path("taskId").asText();
        var trip = complete(task,1455);
        assertEquals(1,trip.at("/budgetSummary/roomNights").asInt());
        assertTrue(trip.at("/dailySchedules/0/recommendHotels").isNull());
        assertEquals("201",trip.at("/dailySchedules/1/recommendHotels/0/id").asText());
        fault("");
        sql.update("UPDATE attraction SET adult_ticket_price=-1 WHERE id=101");
        task = create(1000);
        var missing = await(task,WAITING_FINAL);
        assertEquals("missing",missing.reason().name());
        assertEquals(List.of("第1天门票 江南展馆"),missing.estimate().missing());
        cancel(task,id(),200);
        assertEquals(calls+2,calls());
    }

    @Test void lateReplyCannotWriteAfterCancel() throws Exception {
        var task = create(1000);
        var d1 = first(task);
        wire.release = new CountDownLatch(1);
        wire.arrived = new CountDownLatch(1);
        try {
            decide(task, pick(d1,0),202);
            assertTrue(wire.arrived.await(10, TimeUnit.SECONDS));
            cancel(task,id(),200);
        } finally {
            wire.arrived = null;
            wire.release.countDown();
        }
        Thread.sleep(500);
        await(task,CANCELLED);
        assertEquals(0, history(task));
        assertEquals(1, count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(calls + 1, calls());
    }

    @Test void ownershipPreferenceAndConcurrentDecision() throws Exception {
        var jwt = ctx.getBean(JwtTokenService.class);
        var expired = io.jsonwebtoken.Jwts.builder().claim("userId", user).setExpiration(new Date(1))
                .signWith(io.jsonwebtoken.SignatureAlgorithm.HS256, jwt.getAccessTokenSecret()).compact();
        for (var wrong : Arrays.asList(null,"Bearer invalid","Bearer " + expired,"NotJWT " + auth.substring(7),
                "Bearer " + jwt.generateRefreshToken(new HashMap<>(Map.of("userId",user))))) {
            assertEquals("unauthorized", send(get(API),wrong,401).path("reason").asText());
        }
        var form = form(1000);
        send(post(API).content(json(form)),other,403);
        for (var extra : List.of("owner","price","candidates","graphRevision")) {
            send(post(API).content(json(form.deepCopy().put(extra,"x"))),auth,422);
        }
        for (double value : new double[]{-1, 1.111}) send(post(API).content(json(form(value))),auth,422);
        var revision = id();
        ctx.getBean(TravelPreferenceMapper.class).authorize(user,"历史文化",revision);
        String header = "X-Preference-Revision";
        send(post(API).header(header,id()).content(json(form)),auth,409);
        assertEquals(calls, calls());
        var receipt = send(post(API).header(header,revision).content(json(form)),auth,202);
        assertEquals(receipt,send(post(API).header(header,revision).content(json(form)),auth,202));
        String task = receipt.get("taskId").asText();
        var d1 = first(task);
        String path = API + "/" + task;
        assertEquals(1,send(get(API).param("createRequestId",form.path("requestId").asText()),auth,200).get("items").size());
        assertEquals(0,send(get(API),other,200).get("items").size());
        send(get(path),other,404);
        send(delete(path).header("Idempotency-Key",id()),other,404);
        var choice = pick(d1,1);
        send(post(path + "/decisions").content(json(choice)),other,404);
        ObjectNode forged = json.valueToTree(choice);
        send(post(path + "/decisions").content(json(forged.put("price",1))),auth,422);
        var pool = Executors.newFixedThreadPool(20);
        var gate = new CyclicBarrier(20);
        try {
            var futures = new ArrayList<Future<JsonNode>>();
            for (int i = 0; i < 20; i++) futures.add(pool.submit(() -> {
                gate.await(10,TimeUnit.SECONDS);
                return decide(task,choice,202);
            }));
            var first = futures.get(0).get(15,TimeUnit.SECONDS);
            for (var item : futures) assertEquals(first,item.get(15,TimeUnit.SECONDS));
            assertEquals(first,decide(task,choice,202));
        } finally {
            pool.shutdownNow();
        }
        var trip = complete(task,970);
        assertEquals("历史文化",trip.at("/planning/preferences/0").asText());
        send(get("/agent/plan/" + trip.get("planId").asText()),other,404);
        decide(task,pick(d1,0),409);
        var different = new Decision(choice.requestId(), choice.interactionId(), 1, d1.options().get(0).optionId(),true);
        assertEquals("request_conflict",decide(task,different,409).path("reason").asText());
        assertEquals(1, count("SELECT COUNT(*) FROM plan_run_operation WHERE task_id=? AND action='CHOOSE'",task));
        assertEquals(2, count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(calls + 1, calls());
    }

    @Test void closedCreationAllowsExistingAndEditsSurviveCommitLoss() throws Exception {
        var task = create(1000);
        var d1 = first(task);
        settings.put("ai.budget.graph-rollout","off");
        assertFalse(send(get(API + "/capabilities"),auth,200).path("canCreate").asBoolean());
        send(post(API).content(json(form(1000))),auth,403);
        loseCommit.set(true);
        decide(task,pick(d1,1),202);
        var trip = complete(task,970);
        assertFalse(loseCommit.get());
        var id = trip.get("planId").asText();
        var edits = "/agent/plan/" + id + "/edits/";
        var days = List.of(List.of(new TripEdits.Stop("103",75)),List.of(new TripEdits.Stop("102",60)));
        var edit = new TripEdits.Edit(1,List.of(),days,null,null,false);
        var preview = send(post(edits+"preview").content(json(edit)),auth,200);
        var confirmed = new TripEdits.Edit(1,List.of(),days,preview.get("requestId").asText(),
                preview.get("fingerprint").asText(),true);
        var v2 = send(post(edits+"confirm").content(json(confirmed)),auth,200);
        assertEquals(2,v2.path("version").asInt());
        var row = ctx.getBean(PlanRunMapper.class).lock(user,task);
        var seal = new PlanRunMapper.Seal(user,task,row.epoch,row.frozenDigest);
        assertEquals(Long.parseLong(id),ctx.getBean(PlanSaving.class).save(seal));
        assertEquals(1,history(task));
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_event WHERE task_id=? AND event_kind='complete'",task));
        assertEquals(v2,send(get("/agent/plan/"+id),auth,200));
        assertEquals(trip,send(get("/agent/plan/"+id+"/versions/1"),auth,200));
        assertTrue(ctx.getBean(IPlanHistoryService.class).getPlanContentById(Long.valueOf(id),user,"")
                .contains("必去 [湖畔展馆]"));
        assertEquals(calls + 1,calls());
    }

    @Test void exactLimitOneCentZeroAndPartialNights() throws Exception {
        complete(create(1110),1110);
        var delta = create(1109.99);
        assertEquals(1,first(delta).estimate().overBudgetCents());
        cancel(delta,id(),200);
        var zero = create(0);
        assertEquals(111000, first(zero).estimate().overBudgetCents());
        cancel(zero,id(),200);
        var req = form(2000);
        ((ObjectNode) req.get("plan")).put("checkOut","2030-04-01");
        var none = send(post(API).content(json(req)),auth,202).path("taskId").asText();
        assertEquals(0, complete(none,810).at("/budgetSummary/roomNights").asInt());
        req = form(2000);
        ((ObjectNode) req.get("plan")).put("roomCount",2);
        var rooms = send(post(API).content(json(req)),auth,202).path("taskId").asText();
        assertEquals(2,complete(rooms,1410).at("/budgetSummary/roomNights").asInt());
        sql.update("UPDATE room SET price=0 WHERE id=301");
        assertEquals(0,complete(create(1000),810).at("/budgetSummary/missing").size());
        assertEquals(calls + 6,calls());
    }

    @Test void inventoryChangeDoesNotConfirmAndMissingIsNotFree() throws Exception {
        var task = create(1000);
        var d1 = first(task);
        sql.update("INSERT INTO room_daily_stock VALUES(301,'2030-04-01',0)");
        decide(task,pick(d1,1),202);
        var d2 = await(task,WAITING_FINAL);
        assertEquals("missing",d2.reason().name());
        assertEquals(81000,d2.estimate().totalCents());
        assertEquals(List.of("第1晚房价"), d2.estimate().missing());
        assertEquals(0,history(task));
        assertEquals(0,d2.revisionCount());
        decide(task,pick(d2,0),202);
        var finalPlan = complete(task,810);
        assertEquals(0,finalPlan.at("/dailySchedules/0/recommendHotels").size());
        assertEquals("第1晚房价",finalPlan.at("/budgetSummary/missing/0").asText());
        assertEquals(calls + 1,calls());
    }

    @Test void noCandidatesAndNoHotel() throws Exception {
        sql.update("DELETE FROM room");
        var missing = create(1000);
        assertEquals("missing",await(missing,WAITING_FINAL).reason().name());
        cancel(missing,id(),200);
        sql.update("DELETE FROM attraction");
        var req = form(1000);
        ((ObjectNode) req.get("plan")).remove("constraints");
        var task = send(post(API).content(json(req)), auth,202).path("taskId").asText();
        assertEquals("FetchCandidates",await(task,FAILED).stage());
        assertEquals(0,history(task));
        assertEquals(0,count("SELECT COUNT(*) FROM plan_run WHERE active_user_id=?",user));
        assertEquals(calls + 1,calls());
    }

    @Test void savedPlanCanProposeAndUndoWithoutAnotherInference() throws Exception {
        sql.update("UPDATE attraction SET name='江南公园',tags='自然景观' WHERE id=101");
        var task = create(1110);
        var trip = complete(task,1110);
        var plan = trip.get("planId").asText();
        var change = ctx.getBean(TripAdjustments.class).propose(user, user + 5,
                new TripAdjustments.Selection(plan, 1, List.of()), 1);
        var root = "/agent/plan/" + plan + "/proposals/" + change.proposalId() + "/";
        var confirm = json(Map.of("baseVersion",1,"confirmed",true));
        send(post(root + "confirm").content(confirm),other,404);
        var updated = send(post(root + "confirm").content(confirm),auth,200);
        assertEquals("103",updated.at("/plan/dailySchedules/0/activities/0/id").asText());
        var undo = json(Map.of("baseVersion",2,"confirmed",true));
        var reverted = send(post(root + "undo").content(undo),auth,200);
        assertEquals("101",reverted.at("/plan/dailySchedules/0/activities/0/id").asText());
        assertEquals(3,reverted.path("version").asInt());
        assertEquals(1,history(task));
        assertEquals(calls+1,calls());
    }

    @Test void deadlineAndWrongInternalToken() throws Exception {
        var graph = new BudgetGraphClient();
        org.springframework.test.util.ReflectionTestUtils.setField(graph,"url","http://127.0.0.1:" + port);
        org.springframework.test.util.ReflectionTestUtils.setField(graph,"token","wrong-test-only");
        assertNull(graph.binding());
        var task = create(1000);
        var d1 = first(task);
        var choice = pick(d1,0);
        sql.update("""
                UPDATE plan_run r JOIN plan_run_interaction i ON r.interaction_id=i.interaction_id
                SET r.expires_at=1,i.expires_at=1 WHERE r.task_id=?
                """,task);
        assertEquals("expired",decide(task,choice,410).path("reason").asText());
        await(task,EXPIRED);
        assertEquals(0,history(task));
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_event WHERE task_id=? AND event_kind='expired'",task));
        assertEquals(calls+1,calls());
    }

    @Test void brokenWaitCannotBlockAnotherUser() throws Exception {
        var task = create(1000);
        first(task);
        sql.update("UPDATE plan_run SET expires_at=1 WHERE task_id=?",task);
        var held = await(task,RECONCILING);
        assertTrue(held.actions().isEmpty());
        assertNull(held.interactionId());
        assertEquals(0,history(task));
        assertEquals(task,ctx.getBean(PlanRunMapper.class).active(user));
        user++;
        auth = other;
        settings.put("ai.budget.graph-users", Long.toString(user));
        complete(create(1110),1110);
        assertEquals(calls+2,calls());
    }

    @Test void rollbackCompletionAndRetryOnlyTheFrozenSave() throws Exception {
        sql.execute("""
                CREATE TRIGGER fail_complete BEFORE INSERT ON plan_run_event FOR EACH ROW
                BEGIN IF NEW.event_kind='complete' THEN
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='synthetic failure';
                END IF; END
                """);
        var task = create(1110);
        try {
            await(task,SAVING);
            Thread.sleep(850);
            assertEquals(0,history(task));
            assertEquals("saving",cancel(task,id(),409).path("reason").asText());
            assertEquals(0,count("SELECT COUNT(*) FROM plan_run_event WHERE task_id=? AND event_kind='complete'",task));
        } finally {
            sql.execute("DROP TRIGGER fail_complete");
        }
        complete(task,1110);
        assertEquals(calls+1,calls());
    }

    @Test void wrongParentIsQuarantinedBeforeAnotherGraphWrite() throws Exception {
        var task = create(1000);
        var d1 = first(task);
        settings.put("ai.budget.graph-resume-enabled","false");
        var receipt = ctx.getBean(PlanCommands.class).decide(user, task, pick(d1,0));
        sql.update("UPDATE plan_run SET checkpoint_id='wrong-checkpoint' WHERE task_id=?",task);
        settings.put("ai.budget.graph-resume-enabled","true");
        await(task,RECONCILING);
        assertFalse(wire.writes.containsKey(receipt.operationId()));
        assertEquals(0,history(task));
        assertEquals(calls+1,calls());
    }

    @Test void rejectedAndProvenAbsentReleasesAdmission() throws Exception {
        wire.rejectSelection.set(true);
        var task = create(1000);
        assertEquals("PlanItinerary",await(task,FAILED).stage());
        assertNull(ctx.getBean(PlanRunMapper.class).active(user));
        assertEquals(0,history(task));
        assertEquals(calls,calls());
    }

    @Test void lodging() throws Exception {
        var task = create(1000);
        var choice = pick(first(task), 0);
        decide(task, choice, 202);
        var trip = complete(task, 990);
        assertEquals("202", trip.at("/dailySchedules/0/recommendHotels/0/id").asText());
        assertEquals("101", trip.at("/dailySchedules/0/activities/0/id").asText());
        assertEquals(calls + 1, calls());
    }

    @Test void tickets() throws Exception {
        var task = create(1000);
        var choice = pick(first(task), 1);
        decide(task, choice, 202);
        var trip = complete(task, 970);
        assertEquals("201", trip.at("/dailySchedules/0/recommendHotels/0/id").asText());
        assertEquals("103", trip.at("/dailySchedules/0/activities/0/id").asText());
        assertEquals("10:00", trip.at("/dailySchedules/0/activities/0/visit/start").asText());
        assertEquals(calls + 1, calls());
    }
}
