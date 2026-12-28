package com.hope.chufala.model.vo;

import java.util.List;

/** 一条助手消息的公开执行快照。列表下标标识调用顺序，不含调用参数、结果或模型文本。 */
public record ChatProgress(String conversationId, String messageId, List<Step> steps) {
    public enum Kind { KNOWLEDGE, ATTRACTIONS, HOTELS, ROOMS, WEATHER, ORDERS, QUOTE, CLOCK, PROFILE, TRIP }
    public enum State { RUNNING, DONE, EMPTY, UNAVAILABLE }
    public record Step(Kind kind, State state) {}
}
