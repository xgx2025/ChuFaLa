package com.hope.chufala.infra.stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.AiEvents;
import com.hope.chufala.model.vo.ChatProgress;
import com.hope.chufala.model.vo.AttractionPhotoVO;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Keeps chat output independently of the HTTP connection and replays it by SSE event ID. */
@Slf4j
@Component
public class ChatStreamManager {
    private static final Duration RETENTION = Duration.ofHours(2);
    private static final int BATCH_SIZE = 100;
    // A late producer must not recreate an unbounded event list after deletion or expiry.
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1], KEYS[2]) ~= 2 then return 0 end
            if redis.call('HEXISTS', KEYS[1], 'terminal') == 1 then return -1 end
            if ARGV[3] then redis.call('HSET', KEYS[1], 'progress', ARGV[3]) end
            if ARGV[2] == '1' then redis.call('HSET', KEYS[1], 'terminal', '1') end
            return redis.call('RPUSH', KEYS[2], ARGV[1])
            """, Long.class);
    private static final DefaultRedisScript<List> READ_PROGRESS = new DefaultRedisScript<>("""
            local result = {}
            for _, key in ipairs(KEYS) do
                local meta = redis.call('HMGET', key, 'userId', 'conversationId', 'progress')
                if meta[1] == ARGV[1] and meta[2] == ARGV[2] and meta[3] then
                    table.insert(result, meta[3])
                end
            end
            return result
            """, List.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Map<String, Set<Connection>> connections = new ConcurrentHashMap<>();

    public ChatStreamManager(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    public boolean acquire(Long userId, String token) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("chat:active:" + userId, token, Duration.ofMinutes(6)));
    }

    public void release(Long userId, String token) {
        redis.execute(new DefaultRedisScript<>("""
                if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
                return 0
                """, Long.class), List.of("chat:active:" + userId), token);
    }

    public void requestCancellation(String messageId) {
        redis.opsForValue().set("chat:cancel:" + messageId, "1", Duration.ofMinutes(6));
    }

    public void forget(String messageId) {
        requestCancellation(messageId);
        redis.delete(List.of(metaKey(messageId), eventsKey(messageId)));
    }

    public void interrupted(String messageId) {
        if (Boolean.TRUE.equals(redis.hasKey(eventsKey(messageId)))) {
            publish(messageId, "failed", "生成中断，已保留部分回复");
        }
    }

    public boolean isCancelled(String messageId) {
        return Boolean.TRUE.equals(redis.hasKey("chat:cancel:" + messageId));
    }

    public void create(String messageId, Long userId, String conversationId) {
        redis.opsForHash().putAll(metaKey(messageId), Map.of(
                "userId", userId.toString(), "conversationId", conversationId));
        redis.expire(metaKey(messageId), RETENTION);
        // Both keys receive their TTL before generation starts. Publishing each delta
        // must not block on extra Redis commands on the model's signal thread.
        publish(messageId, "ready", "");
        redis.expire(eventsKey(messageId), RETENTION);
    }

    public boolean belongsTo(String messageId, Long userId) {
        return userId.toString().equals(redis.opsForHash().get(metaKey(messageId), "userId"))
                && Boolean.TRUE.equals(redis.hasKey(eventsKey(messageId)));
    }

    public void publish(String messageId, String type, String data) {
        try {
            String event = objectMapper.writeValueAsString(Map.of("type", type, "data", data));
            if ("ready".equals(type)) redis.opsForList().rightPush(eventsKey(messageId), event);
            else {
                var keys = List.of(metaKey(messageId), eventsKey(messageId));
                Long index = "progress".equals(type) ? redis.execute(APPEND, keys, event, "0", data)
                        : redis.execute(APPEND, keys, event, terminal(type) ? "1" : "0");
                if (terminal(type) || index == null || index <= 0) {
                    AiEvents.record("publish", "chat", messageId, 0, "type", type,
                            "status", index == null ? "unknown" : index > 0 ? "sent" : index == 0 ? "missing" : "closed");
                }
            }
        } catch (RuntimeException failure) {
            AiEvents.record("publish", "chat", messageId, 0, "type", type, "status", "failed");
            throw failure;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存聊天事件", e);
        }
    }

    /** 终态和配图共用一个游标，重连不会出现只收到其一的情况。 */
    public void completeWithPhotos(String conversationId, String messageId, List<AttractionPhotoVO> photos) {
        try {
            publish(messageId, "complete", objectMapper.writeValueAsString(
                    Map.of("conversationId", conversationId, "messageId", messageId, "photos", photos)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("配图序列化失败", e);
        }
    }

    /** 进度复用流的两小时有效期，丢失时不影响回答、报价和历史读取。 */
    public void progress(ChatProgress snapshot) {
        try {
            publish(snapshot.messageId(), "progress", objectMapper.writeValueAsString(snapshot));
        } catch (JsonProcessingException | RuntimeException ignored) {
            log.warn("未能发布聊天进度 messageId={}", snapshot.messageId());
        }
    }

    public Map<String, ChatProgress> recentProgress(Long userId, Long conversationId, List<String> messages) {
        var result = new HashMap<String, ChatProgress>();
        var keys = messages.stream().map(ChatStreamManager::metaKey).toList();
        try {
            for (int i = 0; i < keys.size(); i += BATCH_SIZE) {
                var batch = keys.subList(i, Math.min(i + BATCH_SIZE, keys.size()));
                var snapshots = redis.execute(READ_PROGRESS, batch, userId.toString(), conversationId.toString());
                if (snapshots == null) continue;
                for (Object raw : snapshots) {
                    var snapshot = objectMapper.readValue((String) raw, ChatProgress.class);
                    if (conversationId.toString().equals(snapshot.conversationId())
                            && batch.contains(metaKey(snapshot.messageId()))) {
                        result.put(snapshot.messageId(), snapshot);
                    }
                }
            }
        } catch (JsonProcessingException | RuntimeException ignored) {
            log.warn("未能读取聊天进度 conversationId={}", conversationId);
        }
        return result;
    }

    public SseEmitter subscribe(String messageId, String lastEventId) {
        SseEmitter emitter = new SseEmitter(300_000L);
        subscribe(messageId, lastEventId, emitter);
        return emitter;
    }

    void subscribe(String messageId, String lastEventId, SseEmitter emitter) {
        long cursor = parseEventId(lastEventId);
        Long size = redis.opsForList().size(eventsKey(messageId));
        if (size != null && cursor > size) cursor = 0;
        if (size != null && cursor > 0 && cursor == size) {
            String last = redis.opsForList().index(eventsKey(messageId), cursor - 1);
            if (last != null) {
                try {
                    if (terminal(objectMapper.readTree(last).path("type").asText())) {
                        emitter.complete();
                        return;
                    }
                } catch (JsonProcessingException ex) {
                    emitter.completeWithError(ex);
                    return;
                }
            }
        }
        Connection connection = new Connection(messageId, emitter, cursor);
        emitter.onCompletion(() -> remove(connection));
        emitter.onTimeout(() -> remove(connection));
        emitter.onError(error -> remove(connection));
        connections.computeIfAbsent(messageId, ignored -> ConcurrentHashMap.newKeySet()).add(connection);
        deliver(connection);
    }

    @Scheduled(fixedDelay = 100)
    public void deliverPendingEvents() {
        for (String messageId : connections.keySet()) deliverAll(messageId);
    }

    private void deliverAll(String messageId) {
        for (Connection connection : List.copyOf(connections.getOrDefault(messageId, Set.of()))) {
            deliver(connection);
        }
    }

    private void deliver(Connection connection) {
        synchronized (connection) {
            if (connection.closed) return;
            try {
                if (!Boolean.TRUE.equals(redis.hasKey(metaKey(connection.messageId)))) {
                    sendTerminal(connection, "failed", "聊天流已过期，请重新提问");
                    return;
                }
                while (!connection.closed) {
                    List<String> events = redis.opsForList().range(eventsKey(connection.messageId),
                            connection.cursor, connection.cursor + BATCH_SIZE - 1);
                    if (events == null || events.isEmpty()) return;
                    for (String raw : events) {
                        var event = objectMapper.readTree(raw);
                        String type = event.path("type").asText();
                        String data = event.path("data").asText();
                        long id = ++connection.cursor;
                        if (!send(connection, type, objectMapper.writeValueAsString(data), id)) return;
                        if (terminal(type)) {
                            close(connection);
                            return;
                        }
                    }
                    if (events.size() < BATCH_SIZE) return;
                }
            } catch (Exception e) {
                log.warn("投递聊天事件失败，messageId={}, reason={}", connection.messageId, e.getClass().getSimpleName());
            }
        }
    }

    private static boolean terminal(String type) {
        return "complete".equals(type) || "failed".equals(type) || "cancelled".equals(type);
    }

    private boolean send(Connection connection, String type, String data, long id) {
        try {
            connection.emitter.send(SseEmitter.event().id(Long.toString(id)).name(type).data(data));
            return true;
        } catch (IOException | IllegalStateException e) {
            remove(connection);
            return false;
        }
    }

    private void sendTerminal(Connection connection, String type, String data) throws JsonProcessingException {
        if (send(connection, type, objectMapper.writeValueAsString(data), connection.cursor + 1)) close(connection);
    }

    private void close(Connection connection) {
        remove(connection);
        connection.emitter.complete();
    }

    private void remove(Connection connection) {
        connection.closed = true;
        Set<Connection> active = connections.get(connection.messageId);
        if (active != null) {
            active.remove(connection);
            if (active.isEmpty()) connections.remove(connection.messageId, active);
        }
    }

    private static long parseEventId(String value) {
        if (value == null || !value.matches("[0-9]{1,18}")) return 0;
        try { return Long.parseLong(value); }
        catch (NumberFormatException e) { return 0; }
    }

    private static String metaKey(String messageId) { return "chat:stream:" + messageId; }
    private static String eventsKey(String messageId) { return "chat:events:" + messageId; }

    private static final class Connection {
        private final String messageId;
        private final SseEmitter emitter;
        private long cursor;
        private boolean closed;

        private Connection(String messageId, SseEmitter emitter, long cursor) {
            this.messageId = messageId;
            this.emitter = emitter;
            this.cursor = cursor;
        }
    }
}
