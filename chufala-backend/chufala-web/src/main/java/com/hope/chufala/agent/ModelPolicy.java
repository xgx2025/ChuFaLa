package com.hope.chufala.agent;

import com.hope.chufala.common.exception.ForbiddenException;
import com.hope.chufala.service.IUserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 能力与获准的 Spring AI 客户端。结构化规划有独立授权，不依赖聊天会员权益。 */
@Component
@RequiredArgsConstructor
public class ModelPolicy {
    public static final String STRUCTURED_PLANNING = "deepseek";
    public static final String INTENT = "qwen";
    private final IUserService users;

    public String chat(Long userId, String requested, boolean hasImages) {
        String model = requested == null || requested.isBlank() ? "qwen" : requested;
        if (!"qwen".equals(model) && !"deepseek".equals(model)) {
            throw new IllegalArgumentException("不支持的聊天模型");
        }
        if ("deepseek".equals(model) && !users.isVipUser(userId)) {
            throw new ForbiddenException("DeepSeek 仅对会员开放");
        }
        return hasImages ? "doubao" : model;
    }
}
