package com.hope.chufala.controller;

import com.hope.chufala.agent.AgentService;
import com.hope.chufala.agent.AgentTask;
import com.hope.chufala.agent.TaskStatus;
import com.hope.chufala.agent.tool.*;
import com.hope.chufala.common.constant.ResultCode;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.common.model.vo.Result;
import com.hope.chufala.common.util.ThreadLocalUtils;
import com.hope.chufala.infra.stream.ChatStreamManager;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.infra.task.RedisPlanTaskStore;
import com.hope.chufala.model.dto.ChatRequest;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.entity.AiConversation;
import com.hope.chufala.model.entity.AiMessage;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.model.entity.UploadedFile;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.*;
import io.jsonwebtoken.Claims;
import jakarta.annotation.Resource;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.UrlResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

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
@Slf4j
@RestController
@RequestMapping("/agent")
public class AgentController {
    @Autowired
    private ApplicationContext applicationContext;
    @Resource
    private IPlanHistoryService planHistoryService;
    @Autowired
    private IAiConversationService aiConversationService;
    @Autowired
    private IUserService userService;
    @Autowired
    private IAttachmentService attachmentService;
    @Autowired
    private IAiService aiService;
    @Autowired
    private AgentService agentService;
    @Autowired
    private RedisPlanTaskStore planTaskStore;
    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;
    @Autowired
    private ChatStreamManager chatStreamManager;
    @Resource(name="qwen")
    private ChatClient defaultChatClient;
    @Resource(name="doubao")
    private ChatClient doubaoChatClient;
    @Autowired
    private MessageChatMemoryAdvisor chatMemoryAdvisor;
    @Autowired
    private OrderTools orderTools;
    @Autowired
    private AttractionTools attractionTools;
    @Autowired
    private UserInfoTools userInfoTools;
    @Autowired
    private HotelInfoTools hotelInfoTools;
    @Autowired
    private TimeTools otherTools;

    /** 智能助手的系统提示词：限定旅游领域、规定 Markdown 输出格式与注意事项 */
    private static final String SYSTEM_PROMPT =
            """
                    # 角色：\s
                    - **身份**：旅游网站“出发啦”的AI旅行顾问。
                    - **主要工作内容**：提供旅游相关信息，制定行程规划，仅可生成酒店报价草稿，展示草稿编号和报价，提醒用户登录确认，禁止声称已下单或已付款，可以查询当前时间，同时传递友好和温馨的服务态度。
          
                    # 工作流程/工作任务：\s
                    1. 分析用户问题，确定其是否与旅游相关。
                    2. 如果问题与旅游相关，提供针对性的旅游建议或信息，并融入人情味。
                    3. 如果问题与旅游无关，以幽默的方式拒绝回答，并引导用户回到旅游相关的话题。
            
                   #输出格式要求：\s
                   - 请使用 **纯 Markdown 语法** 组织回答，确保内容结构清晰、层级分明、美观且易于阅读。
                   - 使用 `##` 或 `###` 标题分隔逻辑段落（如“推荐景点”、“旅行小贴士”）。
                   - 列表项请用 `-` 或 `1.` 编写，便于阅读。
                   - 重要信息（如安全提醒、温馨建议）请用 `**加粗**` 强调。
                   - 如涉及代码、日期格式或命令示例，请用代码块（```）包裹。
                   - 避免大段无分段文字，每段不超过3-4行。
                   - 对于图片链接，请直接展示为 Markdown 图片语法：`![描述](图片链接)`。
                   - 建议使用一些小图标，如 `🌟`、`📌`，以增加回答的趣味性和视觉吸引力。
                   - 对于一些关键信息（例如：订单ID）,可以添加字体背景色以突出显示。
            
                    # 注意事项：\s
                    - 确保回答中始终融入人情味，传递友好和关怀的服务态度。
                    - 针对用户的具体需求提供定制化的旅游信息，并适当提醒旅行中的注意事项。
                    - 对于无关旅游的问题，以幽默的方式拒绝，并引导用户回到旅游相关的话题。
                    - 不要在回答中提及景点、酒店、房间的具体ID。
       
            """;


    /** 允许客户端指定的模型白名单，实际 Bean 名与之一致 */
    private static final Set<String> ALLOWED_MODELS = Set.of("deepseek", "qwen");

    private boolean isValidModel(String model) {
        return model != null && ALLOWED_MODELS.contains(model);
    }

    /**
     * 提交行程规划任务
     *
     * @param userPlanDTO 用户规划信息
     * @return 任务ID
     */
    @PostMapping("/plan")
    public Result submitTask(@RequestBody UserPlanDTO userPlanDTO) {
        userPlanDTO.validate();
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        String taskId = planTaskStore.submitTask(userId, userPlanDTO);
        try {
            agentService.planTravel(taskId,userId);    //根据任务ID 异步执行规划任务
        } catch (RejectedExecutionException e) {
            planTaskStore.removeTask(taskId);
            log.warn("行程规划线程池已满，拒绝任务 taskId={}", taskId);
            return Result.fail(ResultCode.SYSTEM_BUSY);
        }
        return Result.ok(taskId);
    }

    @DeleteMapping("/plan/{taskId}")
    public Result cancelPlan(@PathVariable String taskId) {
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        if (planTaskStore.cancel(taskId, userId)) return Result.ok(null);
        var task = planTaskStore.getTask(taskId);
        if (task == null || !userId.equals(task.getUserId())) {
            throw new ResourceNotFoundException("任务不存在");
        }
        // Redis 已拒绝取消。客户端保留订阅，并按任务查询已落库结果。
        return Result.ok(task.getStatus() == TaskStatus.PROCESSING ? "SAVING" : task.getStatus().name());
    }

    /** 任务流过期后仍可凭任务编号查询本人已提交的历史，不依赖最近十条的排序。 */
    @GetMapping("/plan/task/{taskId}")
    public Result queryPlanByTask(@PathVariable String taskId) {
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        var result = planHistoryService.findByTaskId(taskId, userId);
        if (result != null) return Result.ok(result);
        var task = planTaskStore.getTask(taskId);
        if (task == null || !userId.equals(task.getUserId())) {
            throw new ResourceNotFoundException("行程不存在");
        }
        return Result.ok(null);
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
        log.info("进度订阅---任务ID：{}", taskId);
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        AgentTask task = planTaskStore.getTask(taskId);
        if (task == null || !userId.equals(task.getUserId())) {
            throw new ResourceNotFoundException("任务不存在");
        }
        SseEmitter emitter = new SseEmitter(300_000L);
        planProgressStreamManager.subscribe(taskId, emitter, lastEventId);
        return emitter;
    }


    /**
     * 查询历史规划
     *
     * @return 当前用户的规划历史列表
     */
    @GetMapping("/plan/history")
    public Result history() {
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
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
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        TravelItineraryVO planResult = planHistoryService.queryPlanResult(id, userId);
        return Result.ok(planResult);
    }

    /**
     * 智能助手聊天
     *
     * @param chatRequest 对话请求（消息、会话、模型、关联规划、附件）
     * @return 以 text/event-stream 流式返回模型输出；响应头返回会话及助手消息 ID
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> chat(@RequestBody ChatRequest chatRequest) {
        String conversationId = chatRequest.getConversationId();
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        String message = chatRequest.getMessage();
        String planId = chatRequest.getPlanId();
        List<String> fileIds = chatRequest.getFileIds();
        if (message == null || message.isBlank() || message.length() > 4000
                || fileIds != null && (fileIds.size() > 3 || fileIds.stream().distinct().count() != fileIds.size()
                || fileIds.stream().anyMatch(id -> id == null || !id.matches("[0-9]{1,19}")))) {
            throw new IllegalArgumentException("提问限1至4000字，最多附3张不同图片");
        }
        if (conversationId != null && !conversationId.isEmpty() && !conversationId.matches("[0-9]{1,19}")
                || planId != null && !planId.isEmpty() && !planId.matches("[0-9]{1,19}")) {
            throw new IllegalArgumentException("会话或行程编号无效");
        }
        String finalMessage = message;
        if (planId != null && !planId.isEmpty()) {
            // 如果有 planId，说明是和行程规划相关的聊天
            String plan = planHistoryService.getPlanContentById(Long.valueOf(planId), userId);
            finalMessage = "本轮只参考以下选中的行程。回答费用问题时说明缺项，酒店推荐不代表预订。\n"
                    + plan + "\n基于以上行程规划，" + message;
        }
        String modelName = chatRequest.getModel();
        //选择聊天模型
        ChatClient chatClient = defaultChatClient;
        if (isValidModel(modelName)) {
            if ("deepseek".equals(modelName) && !userService.isVipUser(userId)) {
                log.warn("{}是非VIP用户，不可使用 DeepSeek 模型", userId);
                return ResponseEntity.status(403).build();
            }
            chatClient = applicationContext.getBean(modelName, ChatClient.class);
        }
        String token = UUID.randomUUID().toString();
        if (!chatStreamManager.acquire(userId, token)) return ResponseEntity.status(429).build();
        try {
            return startChat(userId, token, chatClient, conversationId, fileIds, message, finalMessage);
        } catch (RuntimeException ex) {
            chatStreamManager.release(userId, token);
            throw ex;
        }
    }

    private ResponseEntity<SseEmitter> startChat(Long userId, String token, ChatClient chatClient,
                                                String conversationId, List<String> fileIds, String message,
                                                String finalMessage) {
        List<UploadedFile> files = fileIds == null || fileIds.isEmpty() ? List.of() : aiService.getFilesByIds(fileIds, userId);
        Long messageId;
        if (conversationId == null || conversationId.isEmpty()) {
            //创建会话，并保存第一条用户消息
            Map<String, Long> result = aiConversationService.createConversationAndSaveFirstMessage(userId, message);
            conversationId = String.valueOf(result.get("conversationId"));
            messageId = result.get("messageId");
        } else {
            //已有会话ID，直接保存用户消息
            aiConversationService.requireConversationOwner(Long.valueOf(conversationId), userId);
            messageId = aiConversationService.saveMessage(conversationId, "user", message);
        }

        // 格式化系统提示，插入当前会话ID
        String finalConversationId = conversationId;
        for (var file : files) attachmentService.saveAttachmentInfo(messageId, file);
        var prompt = (files.isEmpty() ? chatClient : doubaoChatClient).prompt().system(SYSTEM_PROMPT)
                .user(u -> {
                    u.text(finalMessage);
                    attachImages(u, files);
                })
                .advisors(chatMemoryAdvisor)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, finalConversationId))
                .toolContext(Map.of("userId", userId));
        String assistantMessageId = aiConversationService.createAssistantMessageDraft(finalConversationId);
        StringBuilder contentBuilder = new StringBuilder();
        SseEmitter emitter;
        try {
            prompt.toolCallbacks(BoundedToolCallback.wrap(chatStreamManager, assistantMessageId,
                    orderTools, attractionTools, userInfoTools, hotelInfoTools, otherTools));
            chatStreamManager.create(assistantMessageId, userId, finalConversationId);
            emitter = chatStreamManager.subscribe(assistantMessageId, null);
        } catch (RuntimeException ex) {
            aiConversationService.updateAssistantMessageContent(assistantMessageId, "", false);
            throw ex;
        }
        long startedAt = System.currentTimeMillis();
        AtomicBoolean firstOutput = new AtomicBoolean(true);
        var stop = Flux.interval(Duration.ofSeconds(1)).publishOn(Schedulers.boundedElastic())
                .filter(tick -> chatStreamManager.isCancelled(assistantMessageId))
                .next().flatMap(tick -> Mono.error(new CancellationException()));
        Flux.defer(() -> prompt.stream().content())
                .timeout(Duration.ofSeconds(60))
                .takeUntilOther(stop)
                .takeUntilOther(Mono.delay(Duration.ofMinutes(5))
                        .flatMap(tick -> Mono.error(new TimeoutException())))
                .bufferTimeout(32, Duration.ofMillis(80))
                .map(chunks -> String.join("", chunks))
                .filter(content -> !content.isEmpty())
                .subscribeOn(Schedulers.boundedElastic())
                // bufferTimeout emits on a timer worker. Redis and MySQL are blocking I/O.
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(content -> {
                    if (contentBuilder.length() + content.length() > 32000) throw new IllegalStateException("回复超长");
                    if (firstOutput.compareAndSet(true, false)) {
                        log.info("聊天首段输出 messageId={}, elapsedMs={}",
                                assistantMessageId, System.currentTimeMillis() - startedAt);
                    }
                    contentBuilder.append(content);
                    chatStreamManager.publish(assistantMessageId, "delta", content);
                })
                .doFinally(signal -> chatStreamManager.release(userId, token))
                .subscribe(ignored -> {}, error -> {
                    boolean cancelled = error instanceof CancellationException;
                    log.warn("聊天结束 messageId={}, elapsedMs={}, reason={}",
                            assistantMessageId, System.currentTimeMillis() - startedAt, error.getClass().getSimpleName());
                    try {
                        if (cancelled) aiConversationService.cancelAssistantMessage(assistantMessageId, contentBuilder.toString());
                        else aiConversationService.updateAssistantMessageContent(assistantMessageId, contentBuilder.toString(), false);
                    } catch (RuntimeException saveError) {
                        log.error("保存聊天部分回复失败，messageId={}", assistantMessageId, saveError);
                    }
                    try {
                        chatStreamManager.publish(assistantMessageId, cancelled ? "cancelled" : "failed",
                                cancelled ? "已取消回复" : "回复中断，请稍后重试");
                    } catch (RuntimeException publishError) {
                        log.error("发布聊天失败事件失败，messageId={}", assistantMessageId, publishError);
                    }
                }, () -> {
                    log.info("聊天生成完成 messageId={}, elapsedMs={}",
                            assistantMessageId, System.currentTimeMillis() - startedAt);
                    try {
                        aiConversationService.updateAssistantMessageContent(assistantMessageId,
                                contentBuilder.toString(), true);
                    } catch (RuntimeException e) {
                        log.error("保存聊天回复失败，messageId={}", assistantMessageId, e);
                        try {
                            chatStreamManager.publish(assistantMessageId, "failed", "保存回复失败，请稍后重试");
                        } catch (RuntimeException publishError) {
                            log.error("发布聊天失败事件失败，messageId={}", assistantMessageId, publishError);
                        }
                        return;
                    }
                    try {
                        chatStreamManager.publish(assistantMessageId, "complete", "");
                    } catch (RuntimeException publishError) {
                        log.error("发布聊天完成事件失败，messageId={}", assistantMessageId, publishError);
                    }
                });
        return ResponseEntity.ok()
                .header("X-Conversation-Id", conversationId)
                .header("X-Message-Id", assistantMessageId)
                .body(emitter);
    }

    /** 把当前用户的全部附件加入同一条提示。 */
    static void attachImages(ChatClient.PromptUserSpec user, List<UploadedFile> files) {
        for (var file : files) {
            try {
                var resource = new UrlResource(file.getFileUrl());
                String path = resource.getURL().getPath().toLowerCase(Locale.ROOT);
                var type = path.endsWith(".png") ? MediaType.IMAGE_PNG
                        : path.endsWith(".gif") ? MediaType.IMAGE_GIF : MediaType.IMAGE_JPEG;
                user.media(type, resource);
            } catch (IOException ex) {
                throw new IllegalArgumentException("图片地址无效");
            }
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
    public SseEmitter subscribeChat(@PathVariable String messageId,
                                    @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        if (!messageId.matches("[0-9]{1,19}") || !chatStreamManager.belongsTo(messageId, userId)) {
            throw new ResourceNotFoundException("聊天流不存在");
        }
        return chatStreamManager.subscribe(messageId, lastEventId);
    }

    /**
     * 获取历史聊天会话
     *
     * @return 当前用户的会话列表
     */
    @GetMapping("/chat/history")
    public Result getChatHistory() {
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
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
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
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
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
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
        Claims claims = ThreadLocalUtils.get();
        Long userId = claims.get("userId", Long.class);
        List<String> fileIds = aiService.uploadChatFile(files, userId);
        return Result.ok(fileIds);
    }
}
