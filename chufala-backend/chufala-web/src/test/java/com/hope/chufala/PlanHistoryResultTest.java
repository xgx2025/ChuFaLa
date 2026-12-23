package com.hope.chufala;

import com.hope.chufala.agent.PlanningService;
import com.hope.chufala.agent.ChatService;
import com.hope.chufala.agent.ChatEngine;
import com.hope.chufala.agent.ModelPolicy;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hope.chufala.agent.AgentTask;
import com.hope.chufala.agent.TaskStatus;
import com.hope.chufala.agent.tool.*;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.controller.AgentController;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.dto.ChatRequest;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.model.vo.*;
import com.hope.chufala.service.impl.PlanHistoryServiceImpl;
import com.hope.chufala.service.IAiConversationService;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import reactor.core.publisher.Flux;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class PlanHistoryResultTest {
    private final AgentController controller = new AgentController();
    private final PlanHistoryServiceImpl history = new PlanHistoryServiceImpl();
    private final PlanHistoryMapper mapper = mock(PlanHistoryMapper.class);
    private final RedisPlanTaskStore tasks = mock(RedisPlanTaskStore.class);
    private final UserPlanDTO plan = new UserPlanDTO("杭州", 2, LocalDate.of(2030, 4, 1), 3, List.of(), 2000.0);
    private final AtomicReference<PlanHistory> row = new AtomicReference<>();

    @BeforeEach
    void setup() {
        plan.validate();
        var claims = Jwts.claims();
        claims.put("userId", 17L);
        ThreadLocalUtils.set(claims);
        setField(history, "planHistoryMapper", mapper);
        setField(controller, "planHistoryService", history);
        setField(controller, "planning", new PlanningService(null, tasks, null, history));
        when(mapper.insert(any(PlanHistory.class))).thenAnswer(call -> {
            if (!row.compareAndSet(null, call.getArgument(0))) throw new DuplicateKeyException("task_id");
            return 1;
        });
        when(mapper.selectOne(any())).thenAnswer(call -> {
            QueryWrapper<PlanHistory> query = call.getArgument(0);
            String sql = query.getSqlSegment();
            var args = query.getParamNameValuePairs().values();
            var saved = row.get();
            if (saved == null || !sql.contains("user_id") || !args.contains(saved.getUserId())) return null;
            return args.contains(sql.contains("task_id") ? saved.getTaskId() : saved.getId()) ? saved : null;
        });
    }

    @AfterEach
    void cleanup() {
        ThreadLocalUtils.remove();
    }

    @Test
    void firstCompletionRecoveryAndDuplicateAllReturnTheStoredPlan() {
        var first = history.addHistory("task", 17L, LocalDateTime.now(), plan, "路线", new TravelItineraryVO());
        String id = row.get().getId().toString();
        assertEquals(id, first.getPlanId());
        assertEquals("2030-04-01", first.getStartDate());
        assertEquals("2030-04-03", first.getCheckOut());
        first.setPlanId(null);
        assertEquals(id, ((TravelItineraryVO) controller.queryPlanByTask("task").getData()).getPlanId());
        var duplicate = history.addHistory("task", 17L, LocalDateTime.now(), plan, "其他路线", new TravelItineraryVO());
        assertSame(first, duplicate);
        assertEquals(id, duplicate.getPlanId());
        assertThrows(ResourceNotFoundException.class, () -> controller.queryPlanByTask("another"));
        assertNull(history.findByTaskId("task", 18L));
        assertThrows(DuplicateKeyException.class,
                () -> history.addHistory("task", 18L, LocalDateTime.now(), plan, "", new TravelItineraryVO()));
    }

    @Test
    void onlyOwnerCanCompareOriginalAndCommittedVersions() {
        history.addHistory("task", 17L, LocalDateTime.now(), plan, "路线", new TravelItineraryVO());
        long id = row.get().getId();
        when(mapper.latest(id)).thenReturn(new PlanHistoryMapper.Revision(3, "{}"));
        when(mapper.snapshot(id, 2)).thenReturn("{\"destination\":\"已过期\",\"roomCount\":2}");
        assertEquals(1, ((TravelItineraryVO) controller.queryPlanVersion(id, 1).getData()).getVersion());
        assertThrows(ResourceNotFoundException.class, () -> history.queryVersion(id, 18L, 2));
        verify(mapper, never()).snapshot(id, 2);
        var previous = (TravelItineraryVO) controller.queryPlanVersion(id, 2).getData();
        assertEquals(2, previous.getVersion());
        assertEquals("杭州", previous.getDestination());
        assertEquals(2, previous.getRoomCount());
        assertThrows(ResourceNotFoundException.class, () -> history.queryVersion(id, 17L, 0));
        assertThrows(ResourceNotFoundException.class, () -> history.queryVersion(id, 17L, 4));
        assertEquals(3, history.queryPlanResult(id, 17L).getVersion());
    }

    @Test
    void oldHistoryRetainsItsIdentityAndSuppliesHotelAndMissingExpenses() {
        var hotel = new HotelInfoVO();
        hotel.setName("湖滨客舍");
        hotel.setPrice(300.0);
        var day = new DailyScheduleVO();
        day.setDay(1);
        day.setRecommendHotels(List.of(hotel));
        var summary = new BudgetSummaryVO();
        summary.setTotal(870.0);
        summary.setMissing(List.of("餐饮费用"));
        var old = new PlanHistory();
        old.setId(9007199254740993L);
        old.setUserId(17L);
        old.setStartDate(plan.getStartDate());
        old.setDestination("杭州");
        old.setBudget(2000.0);
        old.setDayNum(3);
        old.setPeople(2);
        old.setPlanContent("第1天 湖畔步道");
        old.setPlanResult(new TravelItineraryVO(List.of(day), summary));
        row.set(old);
        var detail = (TravelItineraryVO) controller.queryPlanResult(old.getId()).getData();
        assertEquals("9007199254740993", detail.getPlanId());
        assertNull(detail.getRoomCount());
        String context = history.getPlanContentById(old.getId(), 17L);
        for (String fact : List.of("湖畔步道", "湖滨客舍", "300", "2000", "870", "未计入 餐饮费用")) {
            assertTrue(context.contains(fact), fact);
        }
        assertThrows(ResourceNotFoundException.class, () -> history.getPlanContentById(old.getId(), 18L));
        assertThrows(ResourceNotFoundException.class, () -> history.getPlanContentById(1L, 17L));
    }

    @Test
    void selectedHistoryReachesChatPromptAndReplyEvents() {
        var summary = new BudgetSummaryVO();
        summary.setMissing(List.of("餐饮费用"));
        summary.setTotal(870.0);
        var hotel = new HotelInfoVO();
        hotel.setName("湖滨客舍");
        var day = new DailyScheduleVO();
        day.setDay(1);
        day.setRecommendHotels(List.of(hotel));
        var saved = history.addHistory("older", 17L, LocalDateTime.now().minusDays(1), plan, "湖畔步道",
                new TravelItineraryVO(List.of(day), summary));
        var streams = mock(ChatStreamManager.class);
        when(streams.acquire(eq(17L), anyString())).thenReturn(true);
        var conversations = mock(IAiConversationService.class);
        when(conversations.createAssistantMessageDraft("41")).thenReturn("42");
        var engine = mock(ChatEngine.class);
        var answer = "湖滨客舍，预算2000元，已知870元，缺餐饮费用";
        when(engine.stream(any())).thenAnswer(call -> {
            var request = call.<ChatEngine.Request>getArgument(0);
            String question = request.context().tripContext() + request.question();
            boolean grounded = List.of("湖滨客舍", "2000", "870", "未计入 餐饮费用", "住哪，预算还缺什么")
                    .stream().allMatch(question::contains);
            return Flux.just(grounded ? answer : "未获取选中的行程");
        });
        setField(controller, "chats", new ChatService(engine, new ModelPolicy(null), history, conversations,
                null, null, streams, null));
        var chat = new ChatRequest();
        chat.setConversationId("41");
        chat.setMessage("住哪，预算还缺什么？");
        chat.setPlanId("1");
        assertEquals(404, controller.chat(chat).getStatusCode().value());
        verifyNoInteractions(streams, conversations);
        chat.setPlanId(saved.getPlanId());
        assertEquals("42", controller.chat(chat).getHeaders().getFirst("X-Message-Id"));
        verify(streams, timeout(5000)).publish("42", "complete", "");
        verify(streams).publish("42", "delta", answer);
        verify(conversations).updateAssistantMessageContent("42", answer, true);
    }

    @Test
    void savingIsNotACancellationAndOtherAccountsCannotInspectIt() {
        when(tasks.getTask("saving")).thenReturn(new AgentTask("saving", 17L, plan, TaskStatus.PROCESSING));
        when(tasks.getTask("other")).thenReturn(new AgentTask("other", 18L, plan, TaskStatus.PROCESSING));
        assertEquals("SAVING", controller.cancelPlan("saving").getData());
        assertNull(controller.queryPlanByTask("saving").getData());
        assertThrows(ResourceNotFoundException.class, () -> controller.cancelPlan("other"));
        assertThrows(ResourceNotFoundException.class, () -> controller.queryPlanByTask("other"));
    }
}
