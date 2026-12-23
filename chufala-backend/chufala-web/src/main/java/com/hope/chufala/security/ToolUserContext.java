package com.hope.chufala.security;

import com.hope.chufala.common.exception.ForbiddenException;
import com.hope.chufala.agent.tool.LiveEvidence;

/** 仅由已授权的 Java 消息执行创建，模型参数不能覆盖身份。 */
public record ToolUserContext(Long userId, String messageId, String toolCallId, long deadlineMs, LiveEvidence evidence) {
    public static Long getUserId(ToolUserContext context) {
        if (context == null || context.userId == null) throw new ForbiddenException("缺少用户身份");
        return context.userId;
    }
}
