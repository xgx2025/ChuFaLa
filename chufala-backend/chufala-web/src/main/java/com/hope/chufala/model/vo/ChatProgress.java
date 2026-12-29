package com.hope.chufala.model.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** 公开执行快照。摘要是单独生成的旅行建议依据，不含工具原文或内部推理。 */
public record ChatProgress(String conversationId, String messageId, List<Step> steps) {
    public enum Kind { THINKING, KNOWLEDGE, ATTRACTIONS, HOTELS, ROOMS, WEATHER, ORDERS, QUOTE, CLOCK, PROFILE, TRIP }
    public enum State { RUNNING, DONE, EMPTY, UNAVAILABLE }
    public enum Topic { ROUTE, TRANSIT, TIME, BUDGET, LODGING, SIGHTS, WEATHER, FOOD, PACKING, TICKETS }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Detail(String subject, List<String> items) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Step(Kind kind, State state, List<Topic> topics, Integer elapsedMs, String summary, Detail detail) {
        public Step(Kind kind, State state) { this(kind, state, null, null, null, null); }
    }
}
