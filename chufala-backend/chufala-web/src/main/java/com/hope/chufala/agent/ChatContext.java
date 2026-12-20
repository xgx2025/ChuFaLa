package com.hope.chufala.agent;

import com.hope.chufala.model.entity.AiMessage;
import java.util.ArrayList;
import java.util.List;

/** Both engines use the same completed pairs. Older excerpts are transient and never stored. */
public record ChatContext(List<Turn> history, String summary, String tripContext) {
    public record Turn(String role, String content) {}

    public static ChatContext from(List<AiMessage> rows, String trip) {
        var pairs = new ArrayList<Turn>();
        AiMessage question = null;
        for (var row : rows) {
            if ("user".equals(row.getRole())) {
                question = "COMPLETED".equals(row.getGenerationStatus()) ? row : null;
                continue;
            }
            if (question != null && "assistant".equals(row.getRole())
                    && "COMPLETED".equals(row.getGenerationStatus())
                    // 重读历史仍展示原文。新轮次不能从聊天记录重新引入旧版资料或个性化回答。
                    && !row.getContent().contains("\n\n资料来源　")
                    && !TravelPreferenceService.requestsPreferences(question.getContent())) {
                pairs.add(new Turn("user", clip(question.getContent(), 4000)));
                pairs.add(new Turn("assistant", clip(row.getContent(), 2000)));
            }
            question = null;
        }
        int first = Math.max(0, pairs.size() - 14);
        StringBuilder summary = new StringBuilder();
        for (int i = Math.max(0, first - 10); i < first; i++) {
            var turn = pairs.get(i);
            summary.append(turn.role()).append(" ").append(clip(turn.content(), 160)).append("\n");
        }
        return new ChatContext(List.copyOf(pairs.subList(first, pairs.size())), summary.toString(), clip(trip, 32000));
    }

    private static String clip(String value, int limit) {
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }
}
