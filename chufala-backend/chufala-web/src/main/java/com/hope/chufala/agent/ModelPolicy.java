package com.hope.chufala.agent;

import com.hope.chufala.common.exception.ForbiddenException;
import com.hope.chufala.service.IUserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 聊天模型能力与会员权限。 */
@Component
@RequiredArgsConstructor
public class ModelPolicy {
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
