package com.hope.chufala.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.hope.chufala.mapper.TravelPreferenceMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** 只存本人勾选的兴趣。聊天、任务、旧行程都不能创建或更新授权。 */
@Service
@RequiredArgsConstructor
public class TravelPreferenceService {
    private static final Set<String> TAGS = Set.of("自然风光", "历史文化", "美食探索", "休闲度假");
    private final TravelPreferenceMapper mapper;

    public record Preferences(boolean authorized, List<String> tags, String revision) {}
    public static class Conflict extends RuntimeException {}

    public Preferences get(long user) {
        var saved = mapper.find(user);
        if (saved == null) return new Preferences(false, List.of(), null);
        List<String> tags = saved.tags().isEmpty() ? List.of() : List.of(saved.tags().split(",", -1));
        if (tags.size() > TAGS.size() || !TAGS.containsAll(tags)) throw new Conflict();
        return new Preferences(true, tags, saved.revision());
    }

    public Preferences save(long user, JsonNode body, boolean create) {
        JsonNode input = body.path("tags");
        if (!body.isObject() || body.size() != 2 || !input.isArray() || input.size() > TAGS.size()
                || (create && (input.isEmpty() || !body.path("consent").isBoolean() || !body.get("consent").booleanValue()))
                || (!create && !body.path("revision").isTextual())) {
            throw new IllegalArgumentException();
        }
        var tags = new LinkedHashSet<String>();
        for (var tag : input) {
            if (!tag.isTextual() || !TAGS.contains(tag.textValue()) || !tags.add(tag.textValue())) {
                throw new IllegalArgumentException();
            }
        }
        String next = UUID.randomUUID().toString();
        String value = String.join(",", tags);
        if (create) {
            try {
                mapper.authorize(user, value, next);
            } catch (DuplicateKeyException alreadyAuthorized) {
                throw new Conflict();
            }
        } else {
            String current = body.get("revision").textValue();
            if (current.length() != 36 || mapper.replace(user, value, current, next) != 1) throw new Conflict();
        }
        return new Preferences(true, List.copyOf(tags), next);
    }

    public void revoke(long user) {
        mapper.revoke(user);
    }

    /** 仅在用户主动选择使用且未给本次标签时，将所见版本作为本次行程输入。 */
    public void apply(long user, String revision, UserPlanDTO plan) {
        if (plan.getPreferences() != null && !plan.getPreferences().isEmpty()) return;
        var saved = get(user);
        if (saved.tags().isEmpty() || !saved.revision().equals(revision)) throw new Conflict();
        plan.setPreferences(saved.tags());
    }

    public static boolean requestsPreferences(String message) {
        return message.strip().matches("请?按(?:照)?我的(?:长期)?偏好推荐景点[。！!？?]?");
    }

    public String recommendationContext(long user) {
        var tags = get(user).tags();
        return tags.isEmpty() ? "未设置可用的长期偏好，请询问本次兴趣。\n"
                : "本次可参考的兴趣标签为" + String.join("、", tags)
                + "。本轮明确要求优先，不复述个人设置，不推断其他偏好。\n";
    }
}
