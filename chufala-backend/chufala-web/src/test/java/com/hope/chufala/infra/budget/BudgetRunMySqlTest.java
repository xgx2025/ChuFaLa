package com.hope.chufala.infra.budget;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.*;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.infra.budget.PlanWorkers.Lease;
import com.hope.chufala.mapper.*;
import com.hope.chufala.mapper.PlanRunMapper.Key;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.dto.budget.BudgetContract;
import com.hope.chufala.model.dto.budget.BudgetIdentity;
import com.hope.chufala.model.dto.budget.BudgetContract.*;
import com.hope.chufala.model.dto.budget.BudgetProtocol.*;
import com.hope.chufala.model.dto.budget.InteractivePlan.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;

import static com.hope.chufala.infra.budget.RunLedger.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.FailureReason.*;
import static com.hope.chufala.model.dto.budget.InteractivePlan.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅使用显式指定的独占回环实例。两个 Spring 上下文共享随机库，图端只回送合成增量。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "CHUFALA_TEST_MYSQL_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "CHUFALA_TEST_REDIS_PORT", matches = "[0-9]+")
class BudgetRunMySqlTest {
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    private final String database = "budget_test_" + id().replace("-", "");
    private final String boot = "local:" + "a".repeat(32);
    private final ObjectMapper wire = BudgetContract.mapper();
    private JdbcTemplate admin, sql;
    private DriverManagerDataSource source;
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private AnnotationConfigApplicationContext a, b;
    private PlanAdmission admission;
    private PlanCommands commands;
    private PlanQueries query;
    private PlanRunScanner scan;
    private PlanWorkers workers, other;
    private PlanRunMapper db;
    private BudgetInput input;
    private long user = 120000;

    @BeforeAll
    void setup() throws Exception {
        String url = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("CHUFALA_TEST_MYSQL_PORT")) + "/";
        String password = System.getenv().getOrDefault("CHUFALA_TEST_MYSQL_PASSWORD", "");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "root", password));
        admin.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4");
        source = new DriverManagerDataSource(url + database, "root", password);
        sql = new JdbcTemplate(source);
        String schema = Files.readString(Path.of("../db/chufala_db.sql"));
        for (String name : List.of("plan_history", "travel_preference", "room", "hotel", "hotel_order",
                "room_daily_stock", "hotel_booking_request")) {
            int start = schema.indexOf("CREATE TABLE `" + name + "`");
            if (start < 0) start = schema.indexOf("CREATE TABLE " + name + " (");
            sql.execute(schema.substring(start, schema.indexOf(';', start)));
        }
        sql.update("""
                INSERT INTO plan_history(task_id,id,user_id,start_date,destination,day_num,people,budget,plan_result)
                VALUES('v2',1,7,'2030-01-01','杭州',2,2,1000,'{}'),(NULL,2,7,'2030-01-01','杭州',2,2,1000,'{}')
                """);
        String delta = Files.readString(Path.of("../db/migration/20261226_plan_run.sql"));
        for (String ddl : delta.split(";")) {
            if (ddl.isBlank()) continue;
            assertTrue(schema.replace("\r","").contains(ddl.strip().replace("\r","")));
            sql.execute(ddl);
        }
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHUFALA_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        a = context();
        b = context();
        admission = a.getBean(PlanAdmission.class);
        commands = a.getBean(PlanCommands.class);
        query = a.getBean(PlanQueries.class);
        scan = a.getBean(PlanRunScanner.class);
        workers = a.getBean(PlanWorkers.class);
        other = b.getBean(PlanWorkers.class);
        db = a.getBean(PlanRunMapper.class);
        var sample = fixture("start", StartRequest.class).snapshot();
        input = new BudgetInput(sample.plan(), sample.state(), sample.starts(), List.of(), List.of(),
                sample.roomPrices().stream().map(p -> new RoomPrice(p.hotelId(), p.roomId(), p.date(), p.priceCents(),
                        "2020-01-01T00:00:00Z", p.source())).toList());
    }

    private AnnotationConfigApplicationContext context() throws Exception {
        var factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(source);
        var session = new SqlSessionTemplate(Objects.requireNonNull(factoryBean.getObject()));
        var ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("pilot",
                Map.of("ai.budget.admission-enabled", "true")));
        ctx.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        for (Class<?> type : List.of(PlanRunMapper.class, BudgetRoomMapper.class, TravelPreferenceMapper.class)) {
            session.getConfiguration().addMapper(type);
            ctx.getBeanFactory().registerSingleton(type.getSimpleName(), session.getMapper(type));
        }
        ctx.registerBean(RedisPlanTaskStore.class, () -> new RedisPlanTaskStore(redis, new ObjectMapper().findAndRegisterModules()) {
            @Override public boolean hasActivePlan(long userId) {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return super.hasActivePlan(userId);
            }
            @Override public String submitReserved(Long u, UserPlanDTO plan, String task) {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return super.submitReserved(u, plan, task);
            }
        });
        ctx.register(Transactions.class, RunLedger.class, TravelPreferenceService.class, PlanCommands.class,
                PlanQueries.class, PlanRunScanner.class, PlanWorkers.class, PlanAdmission.class);
        ctx.refresh();
        return ctx;
    }

    @AfterAll
    void stop() {
        if (a != null) a.close();
        if (b != null) b.close();
        if (factory != null) factory.destroy();
        if (admin != null) admin.execute("DROP DATABASE IF EXISTS " + database);
    }

    @BeforeEach void nextUser() { user += 10; }

    private int count(String query, Object... args) { return sql.queryForObject(query, Integer.class, args); }

    private <T> T fixture(String name, Class<T> type) {
        try {
            String file = name.equals("create") ? "public" : "internal";
            return wire.treeToValue(wire.readTree(Path.of("src/test/resources/budget/contract/" + file + ".json").toFile())
                    .get(name).get("body"), type);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private CreatePlan form() { return new CreatePlan(id(), fixture("create", CreatePlan.class).plan(), true); }
    private String start() { return admission.create(user, form(), null).taskId(); }
    private Lease claim(String task) { return workers.claim(new Key(user, task), "A", boot).orElseThrow(); }

    private OperationResult fake(Lease lease, String sample) {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        var reply = fixture(sample, OperationResult.class);
        Outcome outcome = reply.outcome();
        if (outcome instanceof Interrupted wait) {
            var d = wait.draft();
            var first = new Draft(1, 0, BudgetIdentity.evidence(input), null, d.estimate());
            outcome = new Interrupted(first, wait.interruptId(), wait.reason(), signed(lease, first, wait.options()), null);
        } else if (outcome instanceof Ready ready) {
            var d = ready.draft();
            var next = BudgetReview.apply(input, d.delta());
            outcome = new Ready(ready.reason(), new Draft(2, 1, BudgetIdentity.evidence(next), d.delta(), d.estimate()));
        }
        return new OperationResult(lease.operation(), lease.graph(), reply.checkpointId(), reply.usage(), outcome);
    }

    private Lease graph(String task) {
        return graph(task,input);
    }

    private Lease graph(String task,BudgetInput verified) {
        for (String name : List.of("doneFetchCandidates", "donePlanItinerary", "doneWeatherInquiry",
                "doneDistanceCalculation", "stepDone")) {
            var lease = claim(task);
            workers.accept(lease, fake(lease, name), name.equals("stepDone") ? verified : null);
        }
        return claim(task);
    }

    private Snapshot waiting() {
        var lease = graph(start());
        return workers.accept(lease, fake(lease, "interrupt"), null);
    }

    private Decision pick(Snapshot view, int i) {
        return new Decision(id(), view.interactionId(), view.draftVersion(), view.options().get(i).optionId(), true);
    }

    private static void reject(FailureReason reason, Runnable action) {
        assertEquals(reason, assertThrows(PlanConflict.class, action::run).reason);
    }

    private static <T> List<T> race(int n, IntFunction<T> attempt) throws Exception {
        var pool = Executors.newFixedThreadPool(n);
        var gate = new CyclicBarrier(n);
        try {
            var all = new ArrayList<Future<T>>();
            for (int i = 0; i < n; i++) {
                int index = i;
                all.add(pool.submit(() -> {
                    gate.await(15, TimeUnit.SECONDS);
                    return attempt.apply(index);
                }));
            }
            var result = new ArrayList<T>();
            for (var future : all) result.add(future.get(45, TimeUnit.SECONDS));
            return result;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void t4ConcurrentSameKeyReplayAfterD2AndNoHistory() throws Exception {
        var req = form();
        var created = race(8, i -> admission.create(user, req, null));
        assertEquals(1, new HashSet<>(created).size());
        String task = created.get(0).taskId();
        var first = graph(task);
        Snapshot view = workers.accept(first, fake(first, "interrupt"), null);
        assertEquals(WAITING_CHOICE, view.status());
        assertEquals(111000, view.estimate().totalCents());
        var choose = pick(view, 1);
        var receipts = race(20, i -> commands.decide(user, task, choose));
        assertEquals(1, new HashSet<>(receipts).size());
        var lease = workers.recheck(claim(task), input).orElseThrow().lease();
        var ready = fake(lease, "ready");
        var frozen = workers.accept(lease, ready, null);
        assertEquals(2, frozen.draftVersion());
        assertEquals(1, frozen.revisionCount());
        assertEquals(SAVING, frozen.status());
        assertEquals(frozen, workers.accept(lease, ready, null));
        assertEquals(receipts.get(0), commands.decide(user, task, choose));
        assertEquals(created.get(0), admission.create(user, req, null));
        reject(request_conflict, () -> commands.decide(user, task, new Decision(choose.requestId(),
                view.interactionId(), 1, view.options().get(0).optionId(), true)));
        reject(stale_draft, () -> commands.decide(user, task, pick(view, 0)));
        reject(saving, () -> commands.cancel(user, task, id()));
        assertEquals(1, count("SELECT COUNT(*) FROM plan_run_operation WHERE task_id=? AND action='CHOOSE'", task));
        assertEquals(2, count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?", task));
        assertEquals(0, count("SELECT COUNT(*) FROM plan_history WHERE task_id=?", task));
    }

    @Test
    void projectionUsesAvailableSingleRoomAcrossAllNights() {
        sql.update("""
                INSERT INTO hotel(id,name,type,address,city,price,longitude,latitude,location)
                VALUES(201,'近湖',1,'湖畔','杭州',20,120,30,POINT(120,30))
                """);
        sql.update("""
                INSERT INTO room(id,hotel_id,name,price,status,bed,people,stock)
                VALUES(301,201,'双人',300.01,1,'大床',2,1),(302,201,'双人',200,1,'双床',2,2),
                      (303,201,'单人',100,1,'单床',1,2),(304,201,'停用',1,0,'单床',2,2)
                """);
        sql.update("INSERT INTO room_daily_stock VALUES(302,'2030-04-02',0)");
        var p = new Plan("杭州","2030-04-01",3,2,1,List.of(),null,"2030-04-01","2030-04-03",100000);
        var rooms = a.getBean(BudgetRoomMapper.class);
        long now = db.now();
        var prices = rooms.sample(p, List.of(201L));
        assertEquals(2, prices.size());
        assertTrue(prices.stream().allMatch(row -> row.roomId().equals("301") && row.priceCents() == 30001
                && row.source().equals("room.price") && java.time.Instant.parse(row.sampledAt()).toEpochMilli() >= now));
        assertEquals("2030-04-02", prices.get(1).date());
        sql.update("UPDATE room SET stock=0 WHERE id=301");
        assertTrue(rooms.sample(p, List.of(201L)).isEmpty());
        assertEquals(1, count("SELECT COUNT(*) FROM room_daily_stock"));
        assertEquals(0, count("SELECT COUNT(*) FROM hotel_order"));
    }

    @Test
    void t4EventInsertFailureRollsBackDecisionAndDraft() {
        for (Object proxy : List.of(commands, workers, query, other)) assertTrue(AopUtils.isAopProxy(proxy));
        var lease = graph(start());
        String task = lease.operation().taskId();
        var before = query.snapshot(user, task);
        sql.execute("""
                CREATE TRIGGER p3_inject BEFORE INSERT ON plan_run_event FOR EACH ROW
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='synthetic event failure'
                """);
        try {
            assertThrows(DataAccessException.class, () -> workers.accept(lease, fake(lease, "interrupt"), null));
            assertEquals(before, query.snapshot(user, task));
            assertEquals(0, count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?", task));
            assertEquals(0, count("SELECT COUNT(*) FROM plan_run_interaction WHERE task_id=?", task));
        } finally {
            sql.execute("DROP TRIGGER p3_inject");
        }
        var view = workers.accept(lease, fake(lease, "interrupt"), null);
        var choice = pick(view, 1);
        sql.execute("""
                CREATE TRIGGER p3_inject BEFORE INSERT ON plan_run_event FOR EACH ROW
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='synthetic event failure'
                """);
        try {
            assertThrows(DataAccessException.class, () -> commands.decide(user, task, choice));
            assertEquals(view, query.snapshot(user, task));
            assertNull(db.receipt(task, choice.requestId()));
            assertEquals(1, count("SELECT COUNT(*) FROM plan_run_interaction WHERE open_task_id=?", task));
        } finally {
            sql.execute("DROP TRIGGER p3_inject");
        }
        assertEquals(QUEUED, commands.decide(user, task, choice).status());
    }

    @Test
    void t4TwoKeysOneWinnerAndOldCardCannotAffectNextTask() throws Exception {
        var v = waiting();
        var answers = race(20, i -> {
            try {
                commands.decide(user, v.taskId(), pick(v, i % 2));
                return 202;
            } catch (PlanConflict e) {
                return e.reason.httpStatus;
            }
        });
        assertEquals(1, Collections.frequency(answers, 202));
        assertEquals(19, Collections.frequency(answers, 409));
        String cancel = id();
        var cancelled = commands.cancel(user, v.taskId(), cancel);
        var second = start();
        assertEquals(cancelled, commands.cancel(user, v.taskId(), cancel));
        reject(stale_draft, () -> commands.decide(user, second, pick(v, 0)));
        assertEquals("1", query.snapshot(user, second).eventSeq());
    }

    @Test
    void t5IdentityPreferenceRevisionAndFakeOptions() {
        var req = form();
        var pref = a.getBean(TravelPreferenceMapper.class);
        String rev = id();
        pref.authorize(user, "自然风光", rev);
        reject(unauthorized, () -> admission.create(0, req, rev));
        reject(request_conflict, () -> admission.create(user, req, id()));
        var created = admission.create(user, req, rev);
        pref.revoke(user);
        assertEquals(created, admission.create(user, req, rev));
        reject(request_conflict, () -> admission.create(user, req, null));
        String original = db.created(user, req.requestId()).planJson;
        assertEquals(List.of("自然风光"), read(original, Plan.class).preferences());
        commands.cancel(user, created.taskId(), id());
        var v = waiting();
        String task = v.taskId();
        var d = pick(v, 0);
        reject(not_found, () -> query.snapshot(user + 1, task));
        reject(not_found, () -> query.replay(user + 1, task, "0"));
        reject(not_found, () -> commands.cancel(user + 1, task, id()));
        reject(not_found, () -> commands.decide(user + 1, task, d));
        assertTrue(query.list(user + 1, null, null, 10).items().isEmpty());
        reject(invalid_option, () -> commands.decide(user, task, new Decision(id(), v.interactionId(), 1, id(), true)));
        reject(stale_interaction, () -> commands.decide(user, task, new Decision(id(), id(), 1, d.optionId(), true)));
        assertEquals(v, query.snapshot(user, task));
        assertEquals(0, count("SELECT COUNT(*) FROM hotel_booking_request"));
        assertEquals(0, count("SELECT COUNT(*) FROM hotel_order"));
    }

    @Test
    void t6WaitingIgnoresActivityTtlExpiresOnceAtDatabaseDeadline() throws Exception {
        var v = waiting();
        String task = v.taskId();
        var key = new Key(user, task);
        sql.update("UPDATE plan_run SET waiting_since=waiting_since-10800000,created_at=created_at-10800000 WHERE task_id=?", task);
        assertFalse(scan.runnable(512).contains(key));
        assertTrue(workers.claim(key,"A",boot).isEmpty());
        assertFalse(query.expire(key));
        reject(active_task, this::start);
        assertEquals(v, query.snapshot(user, task));
        long now = db.now();
        sql.update("UPDATE plan_run SET expires_at=? WHERE task_id=?", now, task);
        sql.update("UPDATE plan_run_interaction SET expires_at=? WHERE task_id=?", now, task);
        var answers = race(2, i -> {
            if (i == 0) return b.getBean(PlanRunScanner.class).expirePage(512);
            reject(expired, () -> commands.decide(user, task, pick(v,0)));
            return 0L;
        });
        assertTrue(answers.get(0) <= 1);
        assertEquals(EXPIRED, query.snapshot(user, task).status());
        assertNull(db.active(user));
        assertEquals(1, count("SELECT COUNT(*) FROM plan_run_event WHERE task_id=? AND event_kind='expired'", task));
        assertEquals(0, count("SELECT COUNT(*) FROM plan_run_operation WHERE task_id=? AND action='CHOOSE'", task));
        assertNotEquals(task, start());
    }

    @Test
    void t6ReadAndDecisionCanSettleExpiryWithoutScanner() {
        for (int i=0; i<3; i++) {
            var v = waiting();
            var task = v.taskId();
            sql.update("UPDATE plan_run SET expires_at=1 WHERE task_id=?", task);
            sql.update("UPDATE plan_run_interaction SET expires_at=1 WHERE task_id=?", task);
            if (i == 0) reject(expired, () -> commands.decide(user, task, pick(v,0)));
            if (i == 1) assertEquals(EXPIRED, query.snapshot(user, task).status());
            if (i == 2) assertEquals(EXPIRED, query.list(user,null,null,1).items().get(0).status());
            assertNull(db.active(user));
        }
    }

    @Test
    void t6CancelVsSealAndLateAnswer() throws Exception {
        var v = waiting();
        var task = v.taskId();
        commands.decide(user, task, pick(v,1));
        var lease = workers.recheck(claim(task), input).orElseThrow().lease();
        var ready = fake(lease,"ready");
        var outcomes = race(2, i -> {
            try {
                if (i == 0) return commands.cancel(user,task,id()).status();
                return other.accept(lease,ready,null).status();
            } catch (PlanConflict conflict) {
                assertEquals(i == 0 ? saving : request_conflict, conflict.reason);
                return null;
            }
        });
        assertEquals(1, Collections.frequency(outcomes,null));
        var after = query.snapshot(user,task);
        assertTrue(outcomes.contains(after.status()));
        if (after.status() == CANCELLED) reject(request_conflict, () -> workers.accept(lease,ready,null));
        else reject(saving, () -> commands.cancel(user,task,id()));
        assertEquals(after.status() == CANCELLED ? 1 : 2,
                count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(0,count("SELECT COUNT(*) FROM plan_history WHERE task_id=?",task));
    }

    @Test
    void t7TwoContextsFenceExpiredWorkerAndInspectSameOperation() throws Exception {
        var first = graph(start());
        String task = first.operation().taskId();
        workers.renew(first);
        var reply = fake(first,"interrupt");
        var before = query.snapshot(user,task);
        var wrong = new Lease(user,"A","local:"+"b".repeat(32),first.operation(),first.graph(),first.deadline(),false);
        reject(request_conflict, () -> workers.accept(wrong,reply,null));
        var g = first.graph();
        var wrongParent = new GraphRef(g.graphGeneration()+1,g.threadId(),null,0);
        reject(request_conflict, () -> workers.accept(first, new OperationResult(first.operation(),wrongParent,
                reply.checkpointId(),null,reply.outcome()),null));
        var op = first.operation();
        var forged = new Operation(task,op.workflowVersion(),2,op.graphRevision(),op.epoch(),op.operationId(),
                Step.Budget,"0".repeat(64));
        reject(request_conflict, () -> workers.accept(first,new OperationResult(forged,g,reply.checkpointId(),
                null,reply.outcome()),null));
        assertEquals(before,query.snapshot(user,task));
        sql.update("UPDATE plan_run SET lease_until=1 WHERE task_id=?",task);
        reject(request_conflict, () -> workers.renew(first));
        var key = new Key(user,task);
        assertTrue(scan.runnable(512).contains(key));
        var wins = race(2, i -> (i == 0 ? workers : other).claim(key,"java"+i,"local:"+"c".repeat(32)));
        assertEquals(1,wins.stream().filter(Optional::isPresent).count());
        var winner = wins.stream().flatMap(Optional::stream).findFirst().orElseThrow();
        assertTrue(winner.inspectFirst());
        assertEquals(op.operationId(),winner.operation().operationId());
        assertEquals(op.epoch()+1,winner.operation().epoch());
        assertEquals(g,winner.graph());
        reject(request_conflict, () -> workers.accept(first,reply,null));
        var found = fake(winner,"interrupt");
        reject(request_conflict, () -> workers.accept(winner,found,null));
        var wait = other.inspected(winner,new Inspection(InspectionStatus.FOUND,winner.operation(),g,found),null);
        assertEquals(WAITING_CHOICE,wait.status());
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        b.getBean(PlanCommands.class).decide(user,task,pick(wait,1));
        var resumed = other.recheck(other.claim(key,"B",boot).orElseThrow(),input).orElseThrow().lease();
        assertEquals(g.threadId(),resumed.graph().threadId());
        assertEquals(reply.checkpointId(),resumed.graph().expectedCheckpointId());
        var save = fake(resumed,"ready");
        var stale = new GraphRef(1,g.threadId(),"wrong",1);
        reject(request_conflict, () -> other.accept(resumed,new OperationResult(resumed.operation(),stale,
                save.checkpointId(),null,save.outcome()),null));
        assertEquals(SAVING,other.accept(resumed,save,null).status());
    }

    @Test
    void t10ReplayGapTailAndOwnerLookup() {
        var v = waiting();
        String task = v.taskId();
        long seq = Long.parseLong(v.eventSeq());
        var all = query.replay(user,task,"0");
        assertEquals(seq,all.size());
        for (int i=0;i<seq;i++) assertEquals(Integer.toString(i+1),all.get(i).data().eventSeq());
        assertEquals("choice_required", all.get(all.size()-1).event());
        for (String cursor : Arrays.asList(null,"-1","bad",v.eventSeq(),"9999999999999999999")) {
            assertEquals(List.of(new PlanEvent("snapshot",v)),query.replay(user,task,cursor));
        }
        sql.update("UPDATE plan_run_event SET payload=JSON_SET(payload,'$.data.options[0].description','old') WHERE task_id=? AND seq=?",task,seq);
        assertEquals(List.of(new PlanEvent("snapshot",v)),query.replay(user,task,"0"));
        sql.update("UPDATE plan_run_event SET payload=? WHERE task_id=? AND seq=?", json(all.get(all.size()-1)),task,seq);
        sql.update("UPDATE plan_run_event SET deliverable=0 WHERE task_id=? AND seq=2",task);
        assertEquals(List.of(new PlanEvent("snapshot",v)),query.replay(user,task,"1"));
        String publicData = json(all);
        for (String secret : List.of("threadId","checkpoint","interruptId","previewDigest","userId","workerId","boot"))
            assertFalse(publicData.contains(secret));
        var accepted = commands.decide(user,task,pick(v,1));
        assertEquals("decision_accepted",query.replay(user,task,v.eventSeq()).get(0).event());
        var cancelled = commands.cancel(user,task,id());
        assertEquals("cancelled",query.replay(user,task,accepted.eventSeq()).get(0).event());
        assertEquals(CANCELLED,query.replay(user,task,cancelled.eventSeq()).get(0).data().status());
        var req = form();
        var next = admission.create(user,req,null);
        assertEquals(next.taskId(),query.list(user,req.requestId(),null,1).items().get(0).taskId());
        var page = query.list(user,null,null,1);
        assertNotNull(page.nextCursor());
        assertNotEquals(page.items(),query.list(user,null,page.nextCursor(),1).items());
    }

    @Test
    void upgradePreservesV2AndEnforcesIndependentUniqueKeys() {
        assertEquals(2, count("SELECT COUNT(*) FROM plan_history WHERE task_id IS NULL OR task_id='v2'"));
        assertEquals(0, count("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                  AND table_name LIKE 'plan_run%' AND column_comment=''
                """));
        String task = waiting().taskId();
        duplicate("plan_run", task, Map.of("task_id","UUID()", "thread_id","UUID()",
                "create_request_id","UUID()"),"uq_run_active");
        duplicate("plan_run", task, Map.of("task_id","UUID()", "thread_id","UUID()",
                "status","'FAILED'"),"uq_run_create");
        duplicate("plan_run_draft",task,Map.of("draft_version","99"),"uq_draft_source");
        duplicate("plan_run_interaction",task,Map.of("interaction_id","UUID()"),"uq_interaction_open");
        duplicate("plan_run_operation",task,Map.of("operation_id","UUID()", "request_id","UUID()"),"uq_operation_logic");
        duplicate("plan_run_operation",task,Map.of("operation_id","UUID()", "logical_key","UUID()"),"uq_operation_request");
        duplicate("plan_run_event",task,Map.of("seq","9999"),"uq_event_operation");
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run WHERE task_id=?",task));
    }

    private void duplicate(String table, String task, Map<String,String> overrides, String key) {
        var names = sql.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name=? AND generation_expression=''
                ORDER BY ordinal_position
                """,String.class,table);
        String columns = String.join(",",names);
        String values = String.join(",",names.stream().map(c -> overrides.getOrDefault(c,c)).toList());
        String insert = "INSERT INTO " + table + "(" + columns + ") SELECT " + values + " FROM " + table
                + " WHERE task_id=?" + (table.equals("plan_run_operation") ? " AND request_id IS NOT NULL" : "")
                + " LIMIT 1";
        var failure = assertThrows(DuplicateKeyException.class, () -> sql.update(insert,task));
        assertTrue(failure.getMessage().contains(key),failure.getMessage());
    }

    @Test
    void admissionSerializesV2NxAndPilotWithoutSharingRedisTasks() throws Exception {
        var ordinary = a.getBean(RedisPlanTaskStore.class);
        var engine = mock(TravelPlanningEngine.class);
        var planner = new PlanningService(engine, ordinary, null, null);
        a.getAutowireCapableBeanFactory().autowireBean(planner);
        var p = new UserPlanDTO("杭州",2,LocalDate.of(2030,4,1),2,List.of(),1000.0);
        var legacy = planner.submit(user,p);
        assertEquals("python-v2",ordinary.getTask(legacy).getWorkflowVersion());
        var score = redis.opsForZSet().score("plan:active",legacy);
        reject(active_task, this::start);
        scan.expirePage(1);
        assertEquals(score,redis.opsForZSet().score("plan:active",legacy));
        assertTrue(ordinary.cancel(legacy,user));
        var v = waiting();
        assertNull(ordinary.getTask(v.taskId()));
        assertNull(redis.opsForZSet().score("plan:active",v.taskId()));
        assertThrows(RedisPlanTaskStore.AlreadyActive.class, () -> planner.submit(user,p));
        commands.cancel(user,v.taskId(),id());
        var answers = race(2,i -> {
            try {
                return i == 0 ? planner.submit(user,p) : b.getBean(PlanAdmission.class).create(user,form(),null).taskId();
            } catch (PlanConflict | RedisPlanTaskStore.AlreadyActive blocked) {
                return null;
            }
        });
        assertEquals(1,Collections.frequency(answers,null));
        if (answers.get(0) != null) assertTrue(ordinary.cancel(answers.get(0),user));
        else commands.cancel(user,answers.get(1),id());
        var pending = id();
        long revision = db.gate(user).revision();
        commands.reserve(user,pending);
        reject(unavailable, this::start);
        assertThrows(RejectedExecutionException.class, () -> planner.submit(user,p));
        assertEquals(pending,db.gate(user).pendingTaskId());
        commands.release(user,pending);
        reject(unavailable, () -> commands.create(user,form(),null,revision));
        assertNull(db.active(user));
    }

    @Test
    void t7IndependentUsersAndUncertainOperation() throws Exception {
        var ids = race(2,i -> (i == 0 ? admission : b.getBean(PlanAdmission.class)).create(user+i,form(),null).taskId());
        assertNotEquals(ids.get(0),ids.get(1));
        var task = ids.get(0);
        var lease = claim(task);
        workers.uncertain(lease);
        reject(request_conflict, () -> workers.accept(lease,fake(lease,"doneFetchCandidates"),null));
        assertEquals(RECONCILING,query.snapshot(user,task).status());
        assertEquals(QUEUED,query.snapshot(user+1,ids.get(1)).status());
        assertFalse(scan.runnable(512).contains(new Key(user,task)));
        reject(active_task, this::start);
    }

    private OperationResult pause(Lease lease, Draft draft, WaitReason reason, List<Preview> options) {
        return pause(lease, draft, reason, options, null);
    }

    private List<Preview> signed(Lease lease, Draft draft, List<Preview> options) {
        return options.stream().map(p -> new Preview(p.change(), BudgetIdentity.preview(
                lease.operation(), lease.graph(), draft.draftDigest(), p.change()))).toList();
    }

    private OperationResult pause(Lease lease, Draft draft, WaitReason reason, List<Preview> options, RefreshDiff diff) {
        return new OperationResult(lease.operation(),lease.graph(),id(),null,
                new Interrupted(draft,id(),reason,signed(lease, draft, options),diff));
    }

    private Estimate estimate(long limit,long tickets,long rooms) {
        long total = 57000 + tickets + rooms;
        return new Estimate("CNY","GROUP_TOTAL",limit,total,Math.max(0,total-limit),tickets,rooms,9000,48000,
                1,List.of(),List.of("往返大交通"),"2030-03-31T01:00:00Z","合成核价");
    }

    private BudgetInput reprice(long price, String room) {
        var prices = new ArrayList<>(input.roomPrices());
        var p = prices.get(0);
        prices.set(0,new RoomPrice(p.hotelId(),room,p.date(),price,p.sampledAt(),p.source()));
        return new BudgetInput(input.plan(),input.state(),input.starts(),List.of(),List.of(),prices);
    }

    @Test
    void changedRoomOrPriceInvalidatesChoiceWithoutSpendingRevision() {
        var view = waiting();
        String task = view.taskId();
        var decision = pick(view,1);
        var receipt = commands.decide(user,task,decision);
        var lease = claim(task);
        var fresh = reprice(32000L,"301");
        assertTrue(workers.recheck(lease,fresh).isEmpty());
        assertEquals("INVALIDATED",db.work(task,receipt.operationId()).phase());
        reject(request_conflict, () -> workers.accept(lease,fake(lease,"ready"),null));
        var refresh = claim(task);
        var op = db.work(task,refresh.operation().operationId());
        assertEquals("REFRESH", op.action());
        var command = read(op.input(), Refresh.class);
        assertEquals(new Refresh("wait-1", view.interactionId(), fresh), command);
        assertEquals(refresh.operation(), BudgetIdentity.resume(refresh.operation(), refresh.deadline(),
                refresh.graph(), command).operation());
        var preview = new Preview(view.options().get(1).change(),"3".repeat(64));
        var draft = new Draft(2,0,BudgetIdentity.evidence(fresh),null,estimate(100000,24000,32000));
        var next = workers.accept(refresh,pause(refresh,draft,WaitReason.over_budget,List.of(preview),
                new RefreshDiff(1,111000,List.of(RefreshSource.nightly_room))),null);
        assertNotEquals(view.interactionId(),next.interactionId());
        assertEquals(0,next.revisionCount());
        assertEquals(113000,next.estimate().totalCents());
        assertEquals(receipt,commands.decide(user,task,decision));
        reject(stale_draft,() -> commands.decide(user,task,pick(view,0)));
        commands.decide(user,task,pick(next,0));
        var second = claim(task);
        assertTrue(workers.recheck(second,reprice(32000,"399")).isEmpty());
        var same = claim(task);
        var third = new Draft(3,0,BudgetIdentity.evidence(reprice(32000,"399")),null,draft.estimate());
        var last = workers.accept(same,pause(same,third,WaitReason.over_budget,List.of(preview),
                new RefreshDiff(2,113000,List.of(RefreshSource.nightly_room))),null);
        assertNotEquals(next.interactionId(),last.interactionId());
        assertEquals(3,last.draftVersion());
        assertEquals(3,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(2,count("SELECT COUNT(*) FROM plan_run_interaction WHERE task_id=? AND status='INVALIDATED'",task));
    }

    @Test
    void t5RejectWrongBranchForgedPriceOrCandidateAndIncompatibleVersions() {
        var lease = graph(start());
        var task = lease.operation().taskId();
        var v = query.snapshot(user,task);
        var bad = new Draft(1,0,"2".repeat(64),null,estimate(100000,24000,31000));
        var missing = new Preview(new Change(Direction.lodging,1,"201","909",100),"4".repeat(64));
        reject(invalid_request, () -> workers.accept(lease,pause(lease,bad,WaitReason.over_budget,List.of(missing)),null));
        var good = ((Interrupted)fake(lease,"interrupt").outcome()).draft();
        reject(invalid_request, () -> workers.accept(lease,pause(lease,good,WaitReason.over_budget,List.of(missing)),null));
        for (String column : List.of("workflow_version","schema_version","graph_revision")) {
            String old = sql.queryForObject("SELECT " + column + " FROM plan_run WHERE task_id=?",String.class,task);
            sql.update("UPDATE plan_run SET " + column + "='99' WHERE task_id=?",task);
            reject(unavailable, () -> workers.accept(lease,fake(lease,"interrupt"),null));
            sql.update("UPDATE plan_run SET " + column + "=? WHERE task_id=?",old,task);
        }
        assertEquals(v,query.snapshot(user,task));
        var waiting = workers.accept(lease,fake(lease,"interrupt"),null);
        commands.decide(user,task,pick(waiting,0));
        var resume = workers.recheck(claim(task),input).orElseThrow().lease();
        reject(invalid_request, () -> workers.accept(resume,fake(resume,"ready"),null));
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        commands.cancel(user,task,id());
        reject(request_conflict, () -> workers.accept(resume,fake(resume,"ready"),null));
        assertNull(db.active(user));
    }

    @Test
    void t6RoundTotalAndDepartureCapAtDatabaseTime() {
        for (int i=0;i<3;i++) {
            var lease = graph(start());
            String task = lease.operation().taskId();
            long end = db.now()+45000;
            if (i==1) sql.update("UPDATE plan_run SET waited_ms=? WHERE task_id=?",TOTAL_WAIT-60000, task);
            if (i==2) sql.update("UPDATE plan_run SET departure_end=? WHERE task_id=?",end, task);
            var wait = workers.accept(lease,fake(lease,"interrupt"),null);
            long until = java.time.Instant.parse(wait.expiresAt()).toEpochMilli();
            long since = sql.queryForObject("SELECT waiting_since FROM plan_run WHERE task_id=?",Long.class,task);
            assertEquals(i==0 ? since+ROUND : i==1 ? since+60000 : end, until);
            assertEquals(CANCELLED,commands.cancel(user,task,id()).status());
        }
        var old = form();
        var p = new Form("杭州","2001-01-01",1,1,1,List.of(),null,"2001-01-01","2001-01-01",java.math.BigDecimal.ZERO);
        reject(invalid_request, () -> admission.create(user,new CreatePlan(old.requestId(),p,true),null));
        var task = start();
        sql.update("UPDATE plan_run SET deadline=1 WHERE task_id=?",task);
        assertTrue(workers.claim(new Key(user,task),"A",boot).isEmpty());
        assertEquals(FAILED,query.snapshot(user,task).status());
        assertNull(db.active(user));
    }

    @Test
    void unavailablePricesRetryOnlyBeforeGraphWithOriginalReceipt() {
        var v = waiting();
        var task = v.taskId();
        var key = new Key(user,task);
        var choice = pick(v,1);
        var receipt = commands.decide(user,task,choice);
        for (int attempt=0;attempt<3;attempt++) {
            var lease = claim(task);
            assertEquals(receipt.operationId(),lease.operation().operationId());
            assertTrue(workers.recheck(lease,null).isEmpty());
            reject(request_conflict,() -> workers.accept(lease,fake(lease,"ready"),null));
            assertEquals(receipt,commands.decide(user,task,choice));
            if (attempt<2) {
                assertEquals(RECONCILING,query.snapshot(user,task).status());
                assertTrue(other.claim(key,"B",boot).isEmpty());
                sql.update("UPDATE plan_run_operation SET next_check_at=1 WHERE operation_id=?",receipt.operationId());
                assertTrue(scan.runnable(512).contains(key));
            }
        }
        assertEquals(FAILED,query.snapshot(user,task).status());
        assertNull(db.active(user));
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertNull(db.evidence(receipt.operationId()));
    }

    @Test
    void twoRevisionsThenExplicitAcceptanceReusesD3() {
        var base = form().plan();
        var p = new Form(base.destination(),base.startDate(),base.dayNum(),base.people(),base.roomCount(),
                base.preferences(),base.constraints(),base.checkIn(),base.checkOut(),java.math.BigDecimal.valueOf(800));
        var req = new CreatePlan(id(),p,true);
        var task = admission.create(user,req,null).taskId();
        var plan = read(db.created(user,req.requestId()).planJson,Plan.class);
        var low = new BudgetInput(plan,input.state(),input.starts(),List.of(),List.of(),input.roomPrices());
        var first = graph(task,low);
        var hotel = new Change(Direction.lodging,1,"201","202",12000);
        var stop = new Change(Direction.tickets,1,"101","103",14000);
        var changed = BudgetReview.apply(low,hotel);
        var d1 = new Draft(1,0,BudgetIdentity.evidence(low),null,estimate(80000,24000,30000));
        var d2 = new Draft(2,1,BudgetIdentity.evidence(changed),hotel,estimate(80000,24000,18000));
        var d3 = new Draft(3,2,BudgetIdentity.evidence(BudgetReview.apply(changed,stop)),stop,estimate(80000,10000,18000));
        var ticket = new Preview(stop,"5".repeat(64));
        var view = workers.accept(first,pause(first,d1,WaitReason.over_budget,
                List.of(new Preview(hotel,"4".repeat(64)),ticket)),null);
        commands.decide(user,task,pick(view,0));
        var second = workers.recheck(claim(task),low).orElseThrow().lease();
        var next = workers.accept(second,pause(second,d2,WaitReason.over_budget,List.of(ticket)),null);
        commands.decide(user,task,pick(next,0));
        var third = workers.recheck(claim(task),changed).orElseThrow().lease();
        var last = workers.accept(third,pause(third,d3,WaitReason.limit,List.of(new Preview(null,"6".repeat(64)))),null);
        assertEquals(WAITING_FINAL,last.status());
        assertEquals(85000,last.estimate().totalCents());
        assertEquals(2,last.revisionCount());
        reject(invalid_option,() -> commands.decide(user,task,new Decision(id(),last.interactionId(),3,
                next.options().get(0).optionId(),true)));
        commands.decide(user,task,pick(last,0));
        var fourth = workers.recheck(claim(task),BudgetReview.apply(changed,stop)).orElseThrow().lease();
        var accepted = new Draft(3,2,d3.draftDigest(),null,d3.estimate());
        var end = workers.accept(fourth,new OperationResult(fourth.operation(),fourth.graph(),id(),null,
                new Ready(SaveReason.accepted,accepted)),null);
        assertEquals(SAVING,end.status());
        assertEquals(3,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(0,count("SELECT COUNT(*) FROM plan_history WHERE task_id=?",task));
    }

    @Test
    void t6EqualMillisecondExpiresUnderTheSameDatabaseClock() {
        var v = waiting();
        var key = new Key(user,v.taskId());
        long expiry = java.time.Instant.parse(v.expiresAt()).toEpochMilli();
        var tx = new org.springframework.transaction.support.TransactionTemplate(a.getBean(DataSourceTransactionManager.class));
        tx.executeWithoutResult(s -> {
            sql.execute("SET timestamp=" + java.math.BigDecimal.valueOf(expiry-1,3));
            assertEquals(expiry-1,db.now());
            assertFalse(query.expire(key));
            sql.execute("SET timestamp=" + java.math.BigDecimal.valueOf(expiry,3));
            assertEquals(expiry,db.now());
            assertTrue(query.expire(key));
        });
        assertEquals(EXPIRED,query.snapshot(user,v.taskId()).status());
        assertNull(db.active(user));
    }

    @Test
    void cheaperRefreshCannotTurnAnOldChoiceIntoConsent() {
        var v = waiting();
        String task = v.taskId();
        var old = pick(v,1);
        var receipt = commands.decide(user,task,old);
        var fresh = reprice(18000,"301");
        assertTrue(workers.recheck(claim(task), fresh).isEmpty());
        var refresh = claim(task);
        var draft = new Draft(2,0,BudgetIdentity.evidence(fresh),null,estimate(100000,24000,18000));
        assertThrows(IllegalArgumentException.class, () -> new OperationResult(refresh.operation(), refresh.graph(),
                id(),null,new Ready(SaveReason.within_estimate,draft)));
        var options = List.of(new Preview(null,"0".repeat(64)));
        var diff = new RefreshDiff(1,111000,List.of(RefreshSource.nightly_room));
        var forged = pause(refresh, draft, WaitReason.price_changed, options,
                new RefreshDiff(1,111000,List.of(RefreshSource.hotels)));
        reject(invalid_request, () -> workers.accept(refresh,forged,null));
        var response = pause(refresh,draft,WaitReason.price_changed,options,diff);
        var wait = workers.accept(refresh,response,null);
        assertEquals(WAITING_FINAL,wait.status());
        assertEquals(WaitReason.price_changed,wait.reason());
        assertEquals(99000,wait.estimate().totalCents());
        assertEquals(2,wait.draftVersion());
        assertEquals(0,wait.revisionCount());
        assertEquals(diff, wait.refresh());
        assertEquals(wait, workers.accept(refresh,response,null));
        assertEquals(wait, query.snapshot(user, task));
        assertEquals(receipt, commands.decide(user, task, old));
        assertNotEquals(v.interactionId(),wait.interactionId());
        assertEquals(1, wait.options().size());
        assertNull(wait.options().get(0).change());
        assertTrue(other.claim(new Key(user,task),"B",boot).isEmpty());
        reject(stale_draft, () -> commands.decide(user,task,pick(v,0)));
        reject(stale_interaction, () -> commands.decide(user,task,new Decision(id(),v.interactionId(),2,old.optionId(),true)));
        reject(invalid_option, () -> commands.decide(user,task,new Decision(id(),wait.interactionId(),2,old.optionId(),true)));
        reject(request_conflict, () -> commands.decide(user,task,new Decision(old.requestId(),wait.interactionId(),2,
                wait.options().get(0).optionId(),true)));
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=? AND draft_version=1 AND content_digest=?",
                task,BudgetIdentity.evidence(input)));
        assertEquals(1,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=? AND parent_version=1 AND source_kind='REFRESH'",task));
        var confirm = pick(wait,0);
        var accepted = commands.decide(user,task,confirm);
        var before = claim(task);
        var checked = workers.recheck(before,fresh).orElseThrow();
        var proof = (Choose) checked.request().command();
        assertEquals(draft.draftDigest(), proof.evidenceDigest());
        assertEquals(checked.lease().operation(),checked.request().operation());
        assertEquals(response.checkpointId(),checked.request().graph().expectedCheckpointId());
        reject(request_conflict, () -> workers.renew(before));
        sql.update("UPDATE plan_run SET lease_until=1 WHERE task_id=?",task);
        var takeover = other.claim(new Key(user,task),"B",boot).orElseThrow();
        assertTrue(takeover.inspectFirst());
        assertEquals(checked.request().operation().inputDigest(),takeover.operation().inputDigest());
        assertEquals(accepted.operationId(),takeover.operation().operationId());
        assertEquals(proof,read(db.evidence(accepted.operationId()),Choose.class));
        var saved = new OperationResult(takeover.operation(),takeover.graph(),id(),null,
                new Ready(SaveReason.price_confirmed,draft));
        var done = other.inspected(takeover,new Inspection(InspectionStatus.FOUND,takeover.operation(),
                takeover.graph(),saved),null);
        assertEquals(SAVING,done.status());
        assertEquals(accepted,commands.decide(user,task,confirm));
        assertEquals(2,count("SELECT COUNT(*) FROM plan_run_draft WHERE task_id=?",task));
        assertEquals(0,count("SELECT COUNT(*) FROM plan_history WHERE task_id=?",task));
    }

    @Test
    void unknownRefreshKeepsOriginalDraftAndBlocksNewWork() {
        var wait = waiting();
        var task = wait.taskId();
        commands.decide(user,task,pick(wait,0));
        assertTrue(workers.recheck(claim(task),reprice(18000,"301")).isEmpty());
        var refresh = claim(task);
        workers.uncertain(refresh);
        var held = query.snapshot(user,task);
        assertEquals(RECONCILING,held.status());
        assertEquals(1,held.draftVersion());
        assertNull(held.interactionId());
        reject(stale_interaction, () -> commands.decide(user,task,pick(wait,1)));
        assertTrue(other.claim(new Key(user,task),"B",boot).isEmpty());
        assertEquals(0,count("SELECT COUNT(*) FROM plan_history WHERE task_id=?",task));
    }

    @Test
    void readOnlyInspectionAndSyntheticSnapshotSize() throws Exception {
        var v = waiting();
        var task = v.taskId();
        String checks = Files.readString(Path.of("../db/inspection/plan_run.sql")).replaceAll("(?m)^--.*$", "");
        for (String query : checks.split(";")) {
            if (query.isBlank()) continue;
            assertTrue(query.strip().startsWith("SELECT"));
            var rows = sql.queryForList(query);
            if (query.contains(" AS missing_") || query.contains(" AS mismatched_")) {
                assertEquals(0L,((Number)rows.get(0).values().iterator().next()).longValue());
            }
        }
        var sizes = sql.queryForMap("""
                SELECT JSON_STORAGE_SIZE(s.payload) AS candidate_bytes, JSON_STORAGE_SIZE(d.draft_json) AS draft_bytes,
                       JSON_STORAGE_SIZE(r.public_json) AS event_data_bytes
                FROM plan_run r JOIN plan_run_draft d ON d.task_id=r.task_id AND d.draft_version=r.draft_version
                JOIN plan_run_snapshot s ON s.task_id=r.task_id AND s.digest=d.snapshot_digest WHERE r.task_id=?
                """,task);
        assertEquals(3,sizes.size());
        System.out.println("P3 synthetic d1 " + sizes);
        assertEquals(v,query.snapshot(user,task));
    }
}
