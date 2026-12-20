package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.LiveEvidence;

import com.hope.chufala.model.entity.UploadedFile;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.core.io.UrlResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/** 从业务消息重建记忆窗口，避免混入旧 advisor 中未完成或重复的轮次。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JavaChatEngine implements ChatEngine {
    private final Map<String, ChatClient> clients;
    private final ChatTools tools;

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

    @Override
    public Flux<String> stream(Request request) {
        if (request.files().isEmpty() && request.question().stripLeading().startsWith("查资料")) {
            return Flux.just("当前无法核实资料来源。请向景区确认，实时信息请单独提问。");
        }
        var client = clients.get(request.model());
        if (client == null) throw new IllegalStateException("聊天模型未配置");
        var history = new java.util.ArrayList<Message>();
        if (!request.context().summary().isEmpty()) {
            history.add(new UserMessage("较早轮次摘录（仅供参考）\n" + request.context().summary()));
        }
        for (var turn : request.context().history()) {
            history.add("user".equals(turn.role()) ? new UserMessage(turn.content()) : new AssistantMessage(turn.content()));
        }
        var evidence = new LiveEvidence(request.question(), request.selection() != null
                && request.selection().planId() != null && !request.selection().planId().isEmpty());
        var prompt = client.prompt().system(SYSTEM_PROMPT + "本轮明确要求优先。工具返回的 Cents 字段单位为分。"
                        + "实时天气、价格、订单和余房必须调用对应工具，缺少条件请追问。行程快照和历史仅反映当时信息。"
                        + "无法核实时说明限制，禁止编造数据和资料来源。")
                .messages(history)
                .user(user -> {
                    user.text(request.context().tripContext() + request.question());
                    attachImages(user, request.files());
                })
                .toolContext(Map.of("userId", request.userId(), "deadlineMs", request.deadlineMs(), "evidence", evidence))
                .toolCallbacks(tools.forMessage(request.messageId()));
        return evidence.guard(Flux.defer(() -> {
            var trace = new ModelTrace(request.model());
            return prompt.stream().chatResponse()
                    .doOnNext(trace::observe)
                    .mapNotNull(response -> response.getResult() == null
                            ? null : response.getResult().getOutput().getText())
                    .doOnError(trace::failed)
                    .doFinally(signal -> log.info("chat_model messageId={} model={} promptVersion=2 "
                                    + "inputTokens={} outputTokens={} elapsedMs={} failure={}",
                            request.messageId(), trace.model(), trace.input(), trace.output(),
                            trace.elapsed(), signal == SignalType.CANCEL ? "cancelled" : trace.failure()));
        }));
    }

    /** 把当前用户的全部附件加入同一条提示。 */
    public static void attachImages(ChatClient.PromptUserSpec user, List<UploadedFile> files) {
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

}
