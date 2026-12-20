package com.hope.chufala.agent.node;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hope.chufala.agent.AgentService;
import com.hope.chufala.agent.PlanExecution;
import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.agent.AgentTask;
import com.hope.chufala.agent.PlanningService;
import com.hope.chufala.agent.TaskStatus;
import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.config.ThreadPoolConfig;
import com.hope.chufala.controller.AgentController;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.infra.task.RedisPlanTaskStore.ReplayState;
import com.hope.chufala.model.entity.PlanHistory;
import io.jsonwebtoken.Jwts;
import java.beans.Introspector;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用真实 Controller、六节点规划图、历史服务和 SSE。模拟 Redis 与 Mapper 边界。 */
abstract class PlanningEntryFixture extends HangzhouFixture {
    private final RedisPlanTaskStore tasks = mock(RedisPlanTaskStore.class);
    private final PlanProgressStreamManager progress = new PlanProgressStreamManager(tasks);

    void replay(String id, Integer pythonPort) throws Exception {
        var pool = new ThreadPoolConfig().planNodeExecutor();
        pool.initialize();
        var claims = Jwts.claims();
        claims.put("userId", 17L);
        ThreadLocalUtils.set(claims);
        try (var context = new AnnotationConfigApplicationContext()) {
            if (pythonPort != null) {
                TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "ai.planning.selector=python",
                        "ai.internal.url=http://127.0.0.1:" + pythonPort, "ai.internal.token=test-only");
            }
            var beans = context.getBeanFactory();
            beans.registerSingleton("deepseek", model);
            context.register(JavaAttractionSelector.class, PythonAttractionSelector.class);
            context.refresh();
            var selector = context.getBean(AttractionSelector.class);
            if (pythonPort == null) assertInstanceOf(JavaAttractionSelector.class, selector);
            else assertInstanceOf(PythonAttractionSelector.class, selector);
            for (var node : nodes(selector)) {
                beans.registerSingleton(Introspector.decapitalize(node.getClass().getSimpleName()), node);
            }
            beans.registerSingleton("planNodeExecutor", pool);
            beans.registerSingleton("python", mock(PythonPlanClient.class));
            beans.registerSingleton("planTaskStore", tasks);
            beans.registerSingleton("planProgressStreamManager", progress);
            beans.registerSingleton("planHistoryService", history);
            var service = beans.createBean(AgentService.class);
            var controller = new AgentController();
            setField(controller, "planning", new PlanningService(service, tasks, progress, history));
            // standalone MVC 的默认字符串转换器使用 ISO-8859-1。这里与 Boot 的 UTF-8 配置对齐。
            var mvc = MockMvcBuilders.standaloneSetup(controller)
                    .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                            new MappingJackson2HttpMessageConverter()).build();

            stubTask(id, pythonPort != null);
            mvc.perform(post("/agent/plan").contentType(MediaType.APPLICATION_JSON)
                            .content(read("request").toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(id));
            var stream = mvc.perform(get("/agent/progress/{id}", id).accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(request().asyncStarted()).andReturn();
            String sse = stream.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (id.equals("hangzhou") || id.equals("no-tips")) {
                verify(mapper).insert(any(PlanHistory.class));
                verify(tasks).completeTask(eq(new PlanExecution(id, 17L, 1, "Save")), any());
                assertTrue(sse.contains("event:complete"), sse);
                compareResult(sse, id.equals("no-tips"));
            } else {
                verifyNoInteractions(mapper);
                verify(tasks).failTask(argThat(run -> run.id().equals(id)), anyString());
                verify(tasks, never()).checkpoint(argThat(run -> run.step().equals("CalculateBudget")), any(), any());
                verify(tasks, never()).completeTask(any(), any());
                assertTrue(sse.contains("event:failed"), sse);
                assertTrue(sse.contains("规划失败或依赖超时，请稍后重试"), sse);
                assertFalse(sse.contains("event:complete"));
            }
            Files.writeString(Path.of("target/m1-" + (pythonPort == null ? "java" : id) + ".sse"), sse);
        } finally {
            ThreadLocalUtils.remove();
            pool.shutdown();
        }
    }

    private void stubTask(String id, boolean python) {
        var task = new AtomicReference<AgentTask>();
        var terminal = new AtomicReference<ReplayState>();
        when(tasks.submitTask(eq(17L), any())).thenAnswer(call -> {
            task.set(new AgentTask(id, 17L, call.getArgument(1), TaskStatus.PENDING));
            if (python) task.get().setWorkflowVersion("java-select-v1");
            return id;
        });
        when(tasks.getTask(id)).thenAnswer(call -> task.get());
        when(tasks.startTask(any())).thenReturn(true);
        var saved = new AtomicReference<RedisPlanTaskStore.Checkpoint>();
        doAnswer(call -> {
            PlanExecution run = call.getArgument(0);
            TravelPlanState state = call.getArgument(2);
            saved.set(new RedisPlanTaskStore.Checkpoint(task.get().getWorkflowVersion(), 1, run.next().step(),
                    state.masterPlan(), state.candidateAttractions(), state.candidateHotels(), state.itinerarySkeleton(), state.outlook()));
            return null;
        }).when(tasks).checkpoint(any(), any(), any());
        when(tasks.restore(any())).thenAnswer(call -> saved.get());
        when(tasks.frozen(any(), any())).thenAnswer(call -> saved.get());
        when(tasks.completeTask(eq(new PlanExecution(id, 17L, 1, "Save")), any())).thenAnswer(call -> {
            terminal.set(new ReplayState(11, 1, TaskStatus.COMPLETED, null, call.getArgument(1)));
            return true;
        });
        when(tasks.failTask(argThat(run -> run.id().equals(id)), anyString())).thenAnswer(call -> {
            terminal.set(new ReplayState(11, 1, TaskStatus.FAILED, null, null, call.getArgument(1)));
            return true;
        });
        when(tasks.getReplayState(id)).thenAnswer(call -> terminal.get());
    }

    private void compareResult(String sse, boolean missingTips) throws Exception {
        var actual = json.readTree(sse.lines().filter(line -> line.startsWith("data:"))
                .findFirst().orElseThrow().substring(5));
        try (var stream = getClass().getResourceAsStream("/m0/plan.sse")) {
            assertNotNull(stream);
            var expected = json.readTree(new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("data:")).reduce((a, b) -> b).orElseThrow().substring(5));
            actual.get("dailySchedules").forEach(day ->
                    ((ObjectNode) day).put("weatherQueriedAt", "2030-03-31T01:00:00Z"));
            if (missingTips) expected.at("/dailySchedules/0/activities").forEach(activity ->
                    ((ObjectNode) activity).put("tip", ""));
            var planning = ((ObjectNode) actual).remove("planning");
            assertEquals(read("request").get("preferences"),planning.get("preferences"));
            assertFalse(planning.path("prompt").asText().isBlank());
            assertEquals(((ObjectNode) expected).put("version",1), actual);
        }
    }
}
