package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.*;
import com.hope.chufala.infra.stream.ChatStreamManager;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 按消息创建共享调用预算，只注册助手可用的业务工具。 */
@Component
@RequiredArgsConstructor
public class ChatTools {
    private final ChatStreamManager streams;
    private final OrderTools orders;
    private final AttractionTools attractions;
    private final UserInfoTools users;
    private final HotelInfoTools hotels;
    private final TimeTools time;
    private final LiveTravelTools live;
    @Value("${ai.chat.order-tools-enabled:true}")
    private boolean orderToolsEnabled = true;

    public ToolCallback[] forMessage(String messageId) {
        if (!orderToolsEnabled) {
            return BoundedToolCallback.wrap(streams, messageId, attractions, users, hotels, time, live);
        }
        return BoundedToolCallback.wrap(streams, messageId, orders, attractions, users, hotels, time, live);
    }
}
