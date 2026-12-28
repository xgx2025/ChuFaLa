package com.hope.chufala.agent.node;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.agent.*;
import com.hope.chufala.agent.tool.QWeatherClient;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.config.ThreadPoolConfig;
import com.hope.chufala.controller.AgentController;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IHotelService;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import com.hope.chufala.task.PlanRecoveryTask;
import io.jsonwebtoken.Jwts;
import java.net.http.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.*;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** tests/replay.py --workflow 显式启动。隔离实例中只创建本次随机库和合成数据。 */
class WorkflowReplayIT extends HangzhouFixture {
    private final String url = "http://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_AI_PORT"));
    private final String mysql = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT")) + "/";
    private final String password = System.getenv().getOrDefault("CHUFALA_TEST_MYSQL_PASSWORD", "");
    private final String db = "plan_test_" + UUID.randomUUID().toString().replace("-", "");
    private final JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(mysql, "root", password));
    private final LettuceConnectionFactory connection = new LettuceConnectionFactory("127.0.0.1",
            Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
    private final ThreadPoolTaskExecutor pool = new ThreadPoolConfig().planNodeExecutor();
    private final IAttractionService attractions = mock(IAttractionService.class);
    private final IHotelService hotels = mock(IHotelService.class);
    private final QWeatherClient maps = mock(QWeatherClient.class);
    private final PlanHistoryServiceImpl database = spy(new PlanHistoryServiceImpl());
    private final Long user = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    private final BlockingQueue<PlanExecution> queue = new LinkedBlockingQueue<>();
    private StringRedisTemplate redis;
    private RedisPlanTaskStore tasks;
    private AgentService worker;
    private MockMvc mvc;

    @BeforeEach
    void setup() throws Exception {
        admin.execute("CREATE DATABASE " + db);
        var source = new DriverManagerDataSource(mysql + db, "root", password);
        String schema = Files.readString(Path.of("../db/chufala_db.sql"));
        int start = schema.indexOf("CREATE TABLE `plan_history`");
        new JdbcTemplate(source).execute(schema.substring(start, schema.indexOf(";", start)));
        for (var ddl : Files.readString(Path.of("../db/migration/20261220_trip.sql")).split(";"))
            if (!ddl.isBlank()) new JdbcTemplate(source).execute(ddl);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        var session = new SqlSessionTemplate(factory.getObject());
        session.getConfiguration().addMapper(PlanHistoryMapper.class);
        setField(database, "planHistoryMapper", session.getMapper(PlanHistoryMapper.class));
        var raw = read("candidates");
        when(attractions.queryAttractionByCity("杭州")).thenReturn(
                List.of(json.treeToValue(raw.get("attractions"), AttractionInfoVO[].class)));
        when(hotels.findHotelSimpleByCity("杭州")).thenReturn(
                List.of(json.treeToValue(raw.get("hotels"), HotelInfoVO[].class)));
        when(maps.getWeather("杭州")).thenReturn(read("qweather").toString());
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        tasks = spy(new RedisPlanTaskStore(redis, json));
        doReturn(hotels.findHotelSimpleByCity("杭州")).when(hotels).findTripRooms(any());
        pool.initialize();
        worker = worker(tasks);
        var dispatcher = new TravelPlanningEngine() {
            public void planTravel(PlanExecution run) { queue.add(run); }
            public void stop(AgentTask task) { worker.stop(task); }
        };
        var controller = new AgentController();
        setField(controller, "planHistoryService", database);
        setField(controller, "planning", new PlanningService(dispatcher, tasks,
                new PlanProgressStreamManager(tasks), database));
        var claims = Jwts.claims();
        claims.put("userId", user);
        ThreadLocalUtils.set(claims);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                        new MappingJackson2HttpMessageConverter()).build();
    }

    private AgentService worker(RedisPlanTaskStore store) {
        var service = new AgentService();
        var client = new PythonPlanClient(attractions, hotels, new ForecastService(maps, json), store);
        setField(client, "url", url);
        setField(client, "token", "test-only");
        if (System.getenv("CHUFALA_TEST_POOL") != null) {
            setField(client, "endpoints", new com.hope.chufala.agent.PythonEndpoints(
                    System.getenv("CHUFALA_TEST_POOL"), "test-only"));
        }
        setField(service, "python", client);
        setField(service, "planTaskStore", store);
        setField(service, "planProgressStreamManager", new PlanProgressStreamManager(store));
        setField(service, "planHistoryService", database);
        setField(service, "executor", pool);
        return service;
    }

    @AfterEach
    void close() {
        ThreadLocalUtils.remove();
        pool.shutdown();
        if (tasks != null) tasks.stopHeartbeat();
        connection.destroy();
        admin.execute("DROP DATABASE " + db);
    }

    private PlanExecution submit(int budget) throws Exception {
        var body = (ObjectNode) read("request");
        body.put("budget", budget);
        var response = mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON)
                .content(body.toString())).andExpect(status().isOk()).andReturn().getResponse();
        var run = queue.remove();
        assertEquals(run.id(), json.readTree(response.getContentAsByteArray()).path("data").asText());
        assertEquals("python-v2", tasks.getTask(run.id()).getWorkflowVersion());
        return run;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true,false})
    void singleDayHasNoRoomAndCannotDoubleBook(boolean conflict) throws Exception {
        var places = List.of(json.treeToValue(read("candidates").get("attractions"),AttractionInfoVO[].class));
        places.get(0).setOpenTime("09:00-10:00");
        places.get(1).setOpenTime(conflict ? "09:00-10:00" : "09:00-11:30 13:00-17:00");
        places.get(1).setPosition(new Double[]{120.201,30.25});
        when(attractions.queryAttractionByCity("杭州")).thenReturn(places);
        when(maps.getWeather("杭州")).thenReturn("{}");
        var request = (ObjectNode)read("request");
        request.put("dayNum",1).put("checkOut","2030-04-01");
        request.putObject("constraints").putArray("mustVisit").add("湖畔步道").add("南岸展馆");
        mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isOk());
        var run = queue.remove();
        worker.planTravel(run);
        verify(hotels,never()).findTripRooms(any());
        var events = stream(run.id(),0);
        var saved = database.findByTaskId(run.id(),user);
        if (conflict) {
            assertTrue(events.contains("event:failed") && events.contains("冲突") && events.contains("改日"),events);
            assertNull(saved);
            return;
        }
        assertNotNull(saved,events);
        var day = saved.getDailySchedules().get(0);
        assertEquals("暂无预报",day.getWeather());
        assertNull(day.getRecommendHotels());
        assertEquals(0,saved.getBudgetSummary().getRoomNights());
        assertEquals(30,day.getActivities().get(0).getVisit().transitMinutes());
        assertEquals("13:00",day.getActivities().get(1).getVisit().start());
    }

    @Test
    void v2SavesCheaperHotelWithoutWaitingForAChoice() throws Exception {
        var fixture = new BudgetFixture();
        when(attractions.queryAttractionByCity("杭州")).thenReturn(fixture.places);
        when(hotels.findTripRooms(any())).thenReturn(fixture.hotels);
        when(maps.getWeather("杭州")).thenReturn("{}");
        mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON)
                .content(json.writer().without(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                        .writeValueAsBytes(fixture.plan))).andExpect(status().isOk());
        var run = queue.remove();
        worker.planTravel(run);
        var saved = database.findByTaskId(run.id(), user);
        assertNotNull(saved, tasks.getReplayState(run.id()).failureMessage());
        assertEquals(1, database.queryHistory(user).size());
        assertEquals(990d, saved.getBudgetSummary().getTotal());
        assertTrue(saved.getBudgetSummary().isHotelAdjusted());
        assertEquals(202L, saved.getDailySchedules().get(0).getRecommendHotels().get(0).getId());
        assertEquals(1, stream(run.id(), 0).lines().filter("event:complete"::equals).count());
    }

    @Test
    void timedPlanThroughEntry() throws Exception {
        var rooms = hotels.findHotelSimpleByCity("杭州");
        when(hotels.findTripRooms(any())).thenReturn(rooms);
        var response = mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON)
                .content(read("request").toString())).andExpect(status().isOk()).andReturn().getResponse();
        String id = json.readTree(response.getContentAsByteArray()).path("data").asText();
        worker.planTravel(queue.remove());
        var plan = database.findByTaskId(id,user);
        assertNotNull(plan, tasks.getReplayState(id).failureMessage());
        assertEquals("python-v2", plan.getPlanning().workflow());
        assertEquals(3, plan.getPlanning().repairs().size());
        assertEquals(2, plan.getPlanning().ranges().size());
        assertTrue(plan.getPlanning().notes().stream().anyMatch(n -> n.contains("缺少坐标")));
        var stops = plan.getDailySchedules().get(0).getActivities();
        assertEquals("09:00",stops.get(0).getVisit().start());
        assertEquals("10:16",stops.get(1).getVisit().start());
        assertEquals(1575.0,plan.getBudgetSummary().getTotal());
        assertEquals(2,plan.getBudgetSummary().getRoomNights());
        verify(maps,times(1)).getWeather("杭州");
        Files.writeString(Path.of("target/m4-plan.sse"), stream(id,0));
    }

    private String stream(String id, int cursor) throws Exception {
        return mvc.perform(get("/agent/progress/{id}", id).header("Last-Event-ID", cursor)
                        .accept(MediaType.TEXT_EVENT_STREAM)).andExpect(request().asyncStarted()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void verifyCompleted(String id, String scenario) throws Exception {
        var saved = database.findByTaskId(id, user);
        assertNotNull(saved, tasks.getReplayState(id).failureMessage());
        assertEquals(1, database.queryHistory(user).size());
        assertNull(database.findByTaskId(id, user + 1));
        assertEquals(saved, tasks.getReplayState(id).result());
        var full = stream(id, 0);
        assertFalse(full.contains("\"weatherDays\":{}"));
        assertEquals(1, full.lines().filter("event:complete"::equals).count());
        var actual = (ObjectNode) json.readTree(full.lines().filter(line -> line.startsWith("data:"))
                .reduce((a, b) -> b).orElseThrow().substring(5));
        assertEquals(saved.getPlanId(), actual.path("planId").asText());
        mvc.perform(get("/agent/plan/task/{id}", id)).andExpect(jsonPath("$.data.planId").value(saved.getPlanId()));
        mvc.perform(get("/agent/plan/{id}", saved.getPlanId())).andExpect(jsonPath("$.data.planId").value(saved.getPlanId()));
        assertEquals(1, actual.path("version").asInt());
        assertEquals("python-v2", saved.getPlanning().workflow());
        assertEquals(1575d, saved.getBudgetSummary().getTotal());
        assertEquals(2, saved.getBudgetSummary().getRoomNights());
        var expected = read("expected");
        for (var day : saved.getDailySchedules()) {
            int index = day.getDay() - 1;
            assertEquals(expected.path("dates").get(index).asText(), day.getWeatherDate());
            assertEquals(expected.path("weather").get(index).asText(), day.getWeather());
            assertEquals("和风天气", day.getWeatherSource());
            assertEquals(expected.path("attractions").get(index),
                    json.valueToTree(day.getActivities().stream().map(AttractionInfoVO::getId).toList()));
        }
        assertEquals(List.of("candidates", "routes", "logistics", "stays", "budget"),
                tasks.getStageSnapshot(id).stages().stream().map(s -> s.id()).toList());
        assertTrue(tasks.getStageSnapshot(id).stages().stream().allMatch(s -> s.state().equals("COMPLETED")));
        assertEquals(3, tasks.getStageSnapshot(id).stages().get(2).weatherDays().size());
        assertEquals(full.substring(full.indexOf("id:5\n")), stream(id, 4));
        Files.writeString(Path.of("target/m2-" + scenario + ".sse"), full);
        verify(attractions).queryAttractionByCity("杭州");
        verify(hotels).findTripRooms(any());
        verify(maps).getWeather("杭州");
    }

    @Test
    void normal() throws Exception {
        var run = submit(2000);
        var other = new PlanningService(worker, tasks, new PlanProgressStreamManager(tasks), database);
        assertThrows(ResourceNotFoundException.class, () -> other.subscribe(user + 1, run.id(), "0"));
        assertThrows(ResourceNotFoundException.class, () -> other.cancel(user + 1, run.id()));
        worker.planTravel(run);
        verifyCompleted(run.id(), "normal");
        if (System.getenv("CHUFALA_TEST_POOL") != null) {
            var replica = new RedisPlanTaskStore(redis, json);
            assertNotNull(replica.pythonOwner(run));
            assertEquals(tasks.pythonOwner(run), replica.pythonOwner(run));
            assertThrows(java.util.concurrent.CancellationException.class,
                    () -> replica.bindPython(run, "stale"));
        }
    }

    @Test
    void twoOwnersHaveIndependentPythonTasks() throws Exception {
        var first = submit(2000);
        var claims = Jwts.claims();
        claims.put("userId", user + 1);
        ThreadLocalUtils.set(claims);
        var second = submit(2000);
        assertNotEquals(first.id(), second.id());
        worker.planTravel(second);
        worker.planTravel(first);
        for (var run : List.of(first, second)) {
            var plan = database.findByTaskId(run.id(), run.userId());
            assertNotNull(plan);
            assertEquals("python-v2", plan.getPlanning().workflow());
            assertEquals(1575d, plan.getBudgetSummary().getTotal());
        }
        assertNull(database.findByTaskId(first.id(), user + 1));
        assertNull(database.findByTaskId(second.id(), user));
    }

    private static class WorkerExit extends Error {}

    @Test
    void twoTakeoversAndLostInsertResponse() throws Exception {
        var run = submit(2000);
        var id = run.id();
        doAnswer(call -> {
            call.callRealMethod();
            if (call.<PlanExecution>getArgument(0).step().equals("PlanItinerary")) throw new WorkerExit();
            return null;
        }).when(tasks).checkpoint(any(), any(), any());
        assertThrows(WorkerExit.class, () -> worker.planTravel(run));
        assertEquals("WeatherInquiry", tasks.restore(tasks.getTask(id)).nextStep());
        assertEquals(4, tasks.getReplayState(id).lastId());
        tasks.stopHeartbeat();

        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("模拟写库成功后响应丢失");
        }).when(database).addHistory(anyString(), anyLong(), any(), any(), anyString(), any());
        var replacement = new RedisPlanTaskStore(redis, json);
        try {
            var recovery = new PlanRecoveryTask(replacement, worker(replacement));
            redis.opsForZSet().add("plan:active", id, 0);
            recovery.recover();
            assertEquals(2, tasks.getTask(id).getAttempt());
            assertTrue(tasks.getTask(id).isSaving());
            assertEquals(1, database.queryHistory(user).size());
            mvc.perform(delete("/agent/plan/{id}", id)).andExpect(jsonPath("$.data").value("SAVING"));
            redis.opsForZSet().add("plan:active", id, 0);
            recovery.recover();
            assertEquals(3, tasks.getTask(id).getAttempt());
            verify(database, times(1)).addHistory(anyString(), anyLong(), any(), any(), anyString(), any());
            verifyCompleted(id, "recovered");
        } finally {
            replacement.stopHeartbeat();
        }
    }

    @Test
    void stopDuringModel() throws Exception {
        var run = submit(2001);
        var async = CompletableFuture.runAsync(() -> worker.planTravel(run));
        var sync = HttpRequest.newBuilder(URI.create(url + "/test/started")).GET().build();
        assertEquals(200, HttpClient.newHttpClient().send(sync, HttpResponse.BodyHandlers.discarding()).statusCode());
        mvc.perform(delete("/agent/plan/{id}", run.id())).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        async.get(5, TimeUnit.SECONDS);
        var sse = stream(run.id(), 0);
        assertTrue(sse.contains("event:failed") && sse.contains("已取消规划"));
        Files.writeString(Path.of("target/m2-cancel.sse"), sse);
        verify(maps).getWeather("杭州");
        assertTrue(database.queryHistory(user).isEmpty());
    }

    @Test
    void wrongAttemptDoesNotAdvanceOrPersist() throws Exception {
        var run = submit(2002);
        worker.planTravel(run);
        var sse = stream(run.id(), 0);
        assertTrue(sse.contains("event:failed") && sse.contains("规划失败或依赖超时"));
        Files.writeString(Path.of("target/m2-failed.sse"), sse);
        verify(maps).getWeather("杭州");
        assertTrue(database.queryHistory(user).isEmpty());
    }

    @Test
    void unconfirmedSelectionMayRepeatButCandidatesNeverChange() throws Exception {
        var run = submit(2000);
        doAnswer(call -> {
            if (call.<PlanExecution>getArgument(0).step().equals("PlanItinerary")) throw new WorkerExit();
            return call.callRealMethod();
        }).when(tasks).checkpoint(any(), any(), any());
        assertThrows(WorkerExit.class, () -> worker.planTravel(run));
        assertEquals("PlanItinerary", tasks.restore(tasks.getTask(run.id())).nextStep());
        tasks.stopHeartbeat();
        var replacement = new RedisPlanTaskStore(redis, json);
        try {
            assertTrue(replacement.reclaim(run.id()));
            worker(replacement).planTravel(replacement.getTask(run.id()).execution());
            verifyCompleted(run.id(), "retry");
        } finally {
            replacement.stopHeartbeat();
        }
    }

    @Test
    void unavailableWeatherHotelsAndCoordinatesStillAllowAPlan() throws Exception {
        when(maps.getWeather("杭州")).thenThrow(new IllegalStateException());
        when(hotels.findTripRooms(any())).thenReturn(List.of());
        var places = List.of(json.treeToValue(read("candidates").get("attractions"), AttractionInfoVO[].class));
        places.get(0).setPosition(null);
        when(attractions.queryAttractionByCity("杭州")).thenReturn(places);
        var run = submit(2000);
        worker.planTravel(run);
        var result = database.findByTaskId(run.id(), user);
        assertNotNull(result, tasks.getReplayState(run.id()).failureMessage());
        var day = result.getDailySchedules().get(0);
        assertEquals("暂无预报", day.getWeather());
        assertNull(day.getTemperature());
        assertEquals("暂无坐标，暂留30分钟，待核实", day.getActivities().get(0).getDistance());
        assertNull(day.getActivities().get(0).getDrivingTime());
        assertNull(day.getRecommendHotels());
        assertEquals(List.of("第1晚房价", "第2晚房价"), result.getBudgetSummary().getMissing());
        assertEquals(975.0, result.getBudgetSummary().getTotal());
        Files.writeString(Path.of("target/m2-missing.sse"), stream(run.id(), 0));
    }

    @Test
    void concurrentHistoryInsertsReturnOneAuthoritativeRow() throws Exception {
        var id = UUID.randomUUID().toString();
        var plan = json.treeToValue(read("request"), UserPlanDTO.class);
        plan.validate();
        var gate = new CyclicBarrier(2);
        var writers = Executors.newFixedThreadPool(2);
        try {
            Callable<TravelItineraryVO> attempt = () -> {
                gate.await(5, TimeUnit.SECONDS);
                return database.addHistory(id, user, LocalDateTime.now(), plan, "杭州",
                        new TravelItineraryVO());
            };
            var left = writers.submit(attempt);
            var right = writers.submit(attempt);
            assertEquals(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
            assertEquals(left.get(), database.findByTaskId(id, user));
            assertEquals(1, database.queryHistory(user).size());
        } finally {
            writers.shutdownNow();
        }
    }

    @Test
    void unavailableInstanceDefersAndKeepsThePinnedWorkflow() throws Exception {
        var run = submit(2000);
        var client = (PythonPlanClient) org.springframework.test.util.ReflectionTestUtils.getField(worker,"python");
        doAnswer(call -> {
            call.callRealMethod();
            setField(client, "url", "http://127.0.0.1:1");
            return null;
        }).when(tasks).checkpoint(any(), any(), any());
        worker.planTravel(run);
        assertEquals(TaskStatus.PROCESSING, tasks.getTask(run.id()).getStatus());
        var replacement = new RedisPlanTaskStore(redis, json);
        try {
            assertTrue(replacement.reclaim(run.id()));
            var task = replacement.getTask(run.id());
            assertEquals("python-v2", task.getWorkflowVersion());
            assertEquals("PlanItinerary", task.getStep());
            assertEquals(2, task.getAttempt());
            worker(replacement).planTravel(task.execution());
            verifyCompleted(run.id(), "reconnected");
        } finally {
            replacement.stopHeartbeat();
        }
    }
    @Test
    void offlineBeforeFirstCheckpointFailsAndReleasesUser() throws Exception {
        var client = org.springframework.test.util.ReflectionTestUtils.getField(worker, "python");
        setField(client, "url", "http://127.0.0.1:1");
        var first = submit(2000);
        worker.planTravel(first);
        assertTrue(stream(first.id(),0).contains("暂不可用"));
        var second = submit(2000);
        assertTrue(tasks.cancel(second.id(), user));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2100,2101,2102,2103,2104,2105,2106})
    void selectionFaultsThroughV2(int marker) throws Exception {
        var run = submit(marker);
        worker.planTravel(run);
        var saved = database.findByTaskId(run.id(), user);
        if (marker == 2100) {
            assertNotNull(saved);
            assertEquals("",saved.getDailySchedules().get(0).getActivities().get(0).getTip());
        } else {
            assertNull(saved);
            assertTrue(stream(run.id(),0).contains("event:failed"));
        }
    }
}
