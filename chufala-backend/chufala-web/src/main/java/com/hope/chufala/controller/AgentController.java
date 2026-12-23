package com.hope.chufala.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.agent.node.TripAdjustments;
import com.hope.chufala.agent.node.TripEdits;
import com.hope.chufala.agent.node.PlanConstraintException;
import com.hope.chufala.agent.node.ForecastService;
import com.hope.chufala.agent.ChatService;
import com.hope.chufala.agent.PlanningService;
import com.hope.chufala.agent.TravelPreferenceService;
import com.hope.chufala.common.constant.ResultCode;
import com.hope.chufala.common.exception.ForbiddenException;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.common.model.vo.Result;
import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.model.dto.ChatRequest;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.entity.AiConversation;
import com.hope.chufala.model.entity.AiMessage;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.*;
import io.jsonwebtoken.Claims;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * AI 智能体接口。
 *
 * <p>是智能旅行助手的统一入口，覆盖三类能力：
 * <ol>
 *   <li>行程规划：提交异步任务（{@code /plan}）并通过 SSE 订阅进度（{@code /progress/{taskId}}）；</li>
 *   <li>智能对话：以 SSE 流式返回模型回复，支持携带图片附件（由豆包模型做多模态理解）；</li>
 *   <li>会话管理：历史会话与消息的查询、删除，以及图片上传。</li>
 * </ol>
 *
 * <p>模型选择上，默认使用 qwen；deepseek 仅对 VIP 用户开放。所有接口的用户身份
 * 均取自 ThreadLocal 中的 JWT claims。
 *
 * @author 谢光湘
 */
@RestController
@RequestMapping("/agent")
public class AgentController {
    @Autowired
    private PlanningService planning;
    @Autowired
    private TravelPreferenceService preferences;
    @Autowired
    private ChatService chats;
    @Autowired
    private TripAdjustments adjustments;
    @Autowired
    private TripEdits edits;
    @Autowired
    private ForecastService weather;

    @GetMapping("/plan/{planId}/options")
    public Result editOptions(@PathVariable Long planId) {
        return Result.ok(edits.options(userId(), planId));
    }

    @PostMapping("/plan/{planId}/edits/{action:preview|confirm}")
    public ResponseEntity<Result> edit(@PathVariable Long planId, @PathVariable String action,
                                       @RequestBody TripEdits.Edit edit) {
        try {
            if ("preview".equals(action)) return ResponseEntity.ok(Result.ok(edits.preview(userId(), planId, edit)));
            return ResponseEntity.ok(Result.ok(edits.confirm(userId(), planId, edit)));
        } catch (TripAdjustments.Conflict changed) {
            return ResponseEntity.status(409).body(Result.fail(ResultCode.FAIL, "行程或景点资料已更新，请重新预览"));
        } catch (IllegalArgumentException | PlanConstraintException invalid) {
            return ResponseEntity.badRequest().body(Result.fail(ResultCode.FAIL, invalid.getMessage()));
        } catch (ResourceNotFoundException missing) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/plan/{id}/weather")
    public Result planWeather(@PathVariable Long id) {
        return Result.ok(weather.forTrip(planHistoryService.queryPlanResult(id, userId())));
    }

    @PostMapping("/plan/{planId}/proposals/{proposalId}/{action:confirm|reject|undo}")
    public ResponseEntity<Result> decide(@PathVariable Long planId, @PathVariable String proposalId,
                                         @PathVariable String action, @RequestBody JsonNode body) {
        try {
            return ResponseEntity.ok(Result.ok(adjustments.decide(userId(),planId,proposalId,action,body)));
        } catch (TripAdjustments.Conflict changed) {
            return ResponseEntity.status(409).body(Result.fail(ResultCode.FAIL, "行程或提案已更新，请重新比较"));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().build();
        } catch (ResourceNotFoundException missing) {
            return ResponseEntity.notFound().build();
        }
    }
    @Autowired
    private IPlanHistoryService planHistoryService;
    @Autowired
    private IAiConversationService aiConversationService;
    @Autowired
    private IAiService aiService;
    @Autowired
    private ChatStreamManager chatStreamManager;

    private Long userId() {
        Claims claims = ThreadLocalUtils.get();
        return claims.get("userId", Long.class);
    }

    /**
     * 提交行程规划任务
     *
     * @param userPlanDTO 用户规划信息
     * @return 任务ID
     */
    @PostMapping("/plan")
    public Result submitTask(@RequestBody UserPlanDTO userPlanDTO,
                             @RequestHeader(value = "X-Preference-Revision", required = false) String revision) {
        try {
            Long user = userId();
            if (revision != null) preferences.apply(user, revision, userPlanDTO);
            return Result.ok(planning.submit(user, userPlanDTO));
        } catch (TravelPreferenceService.Conflict changed) {
            return Result.fail(ResultCode.FAIL, "长期偏好已变化，请重新查看或仅使用本次选择");
        } catch (RejectedExecutionException ex) {
            return Result.fail(ResultCode.SYSTEM_BUSY);
        }
    }

    @DeleteMapping("/plan/{taskId}")
    public Result cancelPlan(@PathVariable String taskId) {
        return Result.ok(planning.cancel(userId(), taskId));
    }

    /** 任务流过期后仍可凭任务编号查询本人已提交的历史，不依赖最近十条的排序。 */
    @GetMapping("/plan/task/{taskId}")
    public Result queryPlanByTask(@PathVariable String taskId) {
        return Result.ok(planning.find(userId(), taskId));
    }

    /**
     * 订阅规划进度
     *
     * @param taskId 任务 ID
     * @return SSE 发射器，超时时间 5 分钟
     */
    @GetMapping("/progress/{taskId}")
    public SseEmitter subscribeProgress(@PathVariable String taskId,
                                        @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId){
        return planning.subscribe(userId(), taskId, lastEventId);
    }


    /**
     * 查询历史规划
     *
     * @return 当前用户的规划历史列表
     */
    @GetMapping("/plan/history")
    public Result history() {
        Long userId = userId();
        List<PlanHistory> history = planHistoryService.queryHistory(userId);
        return Result.ok(history);
    }

    /**
     * 查询规划的结果
     *
     * @param id 历史记录 ID
     * @return 完整行程结果
     */
    @GetMapping("/plan/{id}")
    public Result queryPlanResult(@PathVariable Long id) {
        Long userId = userId();
        TravelItineraryVO planResult = planHistoryService.queryPlanResult(id, userId);
        return Result.ok(planResult);
    }

    @GetMapping("/plan/{id}/versions/{version}")
    public Result queryPlanVersion(@PathVariable Long id, @PathVariable int version) {
        return Result.ok(planHistoryService.queryVersion(id, userId(), version));
    }

    /**
     * 智能助手聊天
     *
     * @param chatRequest 对话请求（消息、会话、模型、关联规划、附件）
     * @return 以 text/event-stream 流式返回模型输出；响应头返回会话及助手消息 ID
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> chat(@RequestBody ChatRequest chatRequest) {
        try {
            var session = chats.chat(userId(), chatRequest);
            if (session.isEmpty()) return ResponseEntity.status(429).build();
            var reply = session.get();
            return ResponseEntity.ok()
                    .header("X-Conversation-Id", reply.conversationId())
                    .header("X-Message-Id", reply.messageId())
                    .body(reply.emitter());
        } catch (ResourceNotFoundException ex) {
            return ResponseEntity.notFound().build();
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().build();
        } catch (ForbiddenException ex) {
            return ResponseEntity.status(403).build();
        }
    }

    @DeleteMapping("/chat/stream/{messageId}")
    public Result cancelChat(@PathVariable String messageId) {
        Claims claims = ThreadLocalUtils.get();
        if (!messageId.matches("[0-9]{1,19}") || !chatStreamManager.belongsTo(messageId, claims.get("userId", Long.class))) {
            throw new ResourceNotFoundException("聊天流不存在");
        }
        chatStreamManager.requestCancellation(messageId);
        return Result.ok(null);
    }

    @GetMapping(value = "/chat/stream/{messageId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> subscribeChat(@PathVariable String messageId,
                                    @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        Long userId = userId();
        if (!messageId.matches("[0-9]{1,19}") || !chatStreamManager.belongsTo(messageId, userId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(chatStreamManager.subscribe(messageId, lastEventId));
    }

    /**
     * 获取历史聊天会话
     *
     * @return 当前用户的会话列表
     */
    @GetMapping("/chat/history")
    public Result getChatHistory() {
        Long userId = userId();
        List<AiConversation> conversations = aiConversationService.getConversationListByUserId(userId);
        return Result.ok(conversations);
    }


    /**
     * 查询指定会话下的全部消息。
     *
     * @param id 会话 ID
     * @return 消息列表
     */
    @GetMapping("/chat/{id}")
    public Result getChatById(@PathVariable Long id) {
        Long userId = userId();
        List<AiMessage> conversation = aiConversationService.getConversationById(id, userId);
        return Result.ok(conversation);
    }

    /**
     * 删除指定会话。
     *
     * @param id 会话 ID
     * @return 操作结果
     */
    @DeleteMapping("/chat/{id}")
    public Result deleteChatById(@PathVariable Long id) {
        Long userId = userId();
        aiConversationService.deleteConversationById(id, userId);
        return Result.ok(null);
    }

    /**
     * 上传对话图片附件。
     *
     * @param files 上传的图片文件
     * @return 文件 ID 列表
     */
    @PostMapping("/chat-image")
    public Result uploadChatImage(@RequestParam("files")MultipartFile[] files){
        Long userId = userId();
        List<String> fileIds = aiService.uploadChatFile(files, userId);
        return Result.ok(fileIds);
    }
}
