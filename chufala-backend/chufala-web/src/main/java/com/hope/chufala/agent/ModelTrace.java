package com.hope.chufala.agent;

import org.springframework.ai.chat.model.ChatResponse;

/** 仅收集单次调用元数据。流式响应取最后一份上游用量，未提供时留空。 */
public final class ModelTrace {
    private final long started = System.nanoTime();
    private String model;
    private Integer input;
    private Integer output;
    private String failure = "none";

    public ModelTrace(String model) {
        this.model = model;
    }

    public void observe(ChatResponse response) {
        if (response == null || response.getMetadata() == null) return;
        var meta = response.getMetadata();
        if (meta.getModel() != null && meta.getModel().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}")) {
            model = meta.getModel();
        }
        var usage = meta.getUsage();
        if (usage != null && usage.getTotalTokens() != null && usage.getTotalTokens() > 0) {
            input = usage.getPromptTokens();
            output = usage.getCompletionTokens();
        }
    }

    public void failed(Throwable cause) {
        failure = cause.getClass().getSimpleName();
    }

    public void emptyResponse() {
        failure = "empty_response";
    }

    public String failure() { return failure; }

    public String model() { return model; }
    public Integer input() { return input; }
    public Integer output() { return output; }
    public long elapsed() { return (System.nanoTime() - started) / 1_000_000; }
}
