package com.hope.chufala.infra.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.AgentTask;
import com.hope.chufala.agent.TaskStatus;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Redis 中的行程规划任务。每个任务占用一个带过期时间的 Hash。 */
@Component
public class RedisPlanTaskStore {

    private static final String KEY_PREFIX = "task:plan:";
    private static final String WORKER_KEY_PREFIX = "task:plan:worker:";
    private static final String ACTIVE = "plan:active";
    static final Duration ACTIVE_TTL = Duration.ofHours(24);
    static final Duration FINISHED_TTL = Duration.ofHours(2);
    static final int EVENT_HISTORY_LIMIT = 512;
    private static final Duration WORKER_TTL = Duration.ofMinutes(1);
    private static final List<String> STAGE_IDS = List.of("candidates", "routes", "logistics", "stays", "budget");

    private static final DefaultRedisScript<Long> CREATE_SCRIPT = script("""
            local user = 'plan:user:' .. ARGV[2]
            if not redis.call('SET', user, ARGV[1], 'NX', 'PX', ARGV[6]) then return 0 end
            redis.call('ZADD', 'plan:active', ARGV[4], ARGV[1])
            redis.call('HSET', KEYS[1], 'taskId', ARGV[1], 'userId', ARGV[2],
                'userPlan', ARGV[3], 'status', 'PENDING', 'createdAt', ARGV[4],
                'workerId', ARGV[5])
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            return 1
            """);
    private static final String RELEASE = """
            redis.call('ZREM', 'plan:active', redis.call('HGET', KEYS[1], 'taskId'))
            local user = 'plan:user:' .. redis.call('HGET', KEYS[1], 'userId')
            if redis.call('GET', user) == redis.call('HGET', KEYS[1], 'taskId') then redis.call('DEL', user) end
            """;
    private static final DefaultRedisScript<Long> START_SCRIPT = script("""
            if redis.call('HGET', KEYS[1], 'status') ~= 'PENDING' then return 0 end
            if redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[2] then return 0 end
            redis.call('HSET', KEYS[1], 'status', 'PROCESSING')
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            return 1
            """);
    private static final DefaultRedisScript<Long> COMPLETE_SCRIPT = script("""
            if redis.call('HGET', KEYS[1], 'status') ~= 'PROCESSING' then return 0 end
            if redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[4] then return 0 end
            """ + RELEASE + """
            redis.call('HDEL', KEYS[1], 'checkpoint')
            redis.call('HSET', KEYS[1], 'status', 'COMPLETED', 'result', ARGV[1])
            local id = redis.call('HINCRBY', KEYS[1], 'eventSeq', 1)
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'complete',
                'event:' .. id .. ':data', '')
            if id > tonumber(ARGV[3]) then
                local old = id - tonumber(ARGV[3])
                redis.call('HDEL', KEYS[1], 'event:' .. old .. ':type', 'event:' .. old .. ':data')
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 1
            """);
    private static final DefaultRedisScript<Long> FAIL_SCRIPT = script("""
            local status = redis.call('HGET', KEYS[1], 'status')
            if status ~= 'PENDING' and status ~= 'PROCESSING' then return 0 end
            if ARGV[4] == 'cancel' then
                if redis.call('HGET', KEYS[1], 'userId') ~= ARGV[5] or redis.call('HEXISTS', KEYS[1], 'saving') == 1 then return 0 end
            elseif redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[4] then return 0 end
            """ + RELEASE + """
            redis.call('HDEL', KEYS[1], 'checkpoint')
            redis.call('HSET', KEYS[1], 'status', 'FAILED', 'failureMessage', ARGV[2])
            local currentStage = redis.call('HGET', KEYS[1], 'currentStage')
            if currentStage then
                redis.call('HSET', KEYS[1], 'stage:' .. currentStage .. ':state', 'FAILED')
                redis.call('HINCRBY', KEYS[1], 'progressSeq', 1)
            end
            redis.call('HDEL', KEYS[1], 'result')
            local id = redis.call('HINCRBY', KEYS[1], 'eventSeq', 1)
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'failed',
                'event:' .. id .. ':data', ARGV[2])
            if id > tonumber(ARGV[3]) then
                local old = id - tonumber(ARGV[3])
                redis.call('HDEL', KEYS[1], 'event:' .. old .. ':type', 'event:' .. old .. ':data')
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            return 1
            """);
    private static final DefaultRedisScript<Long> PROGRESS_SCRIPT = script("""
            if redis.call('HGET', KEYS[1], 'status') ~= 'PROCESSING' then return 0 end
            redis.call('HSET', KEYS[1], 'progressNode', ARGV[1],
                'progressMessage', ARGV[2], 'progressAt', ARGV[3])
            local id = redis.call('HINCRBY', KEYS[1], 'eventSeq', 1)
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'progress',
                'event:' .. id .. ':data', cjson.encode({node=ARGV[1], message=ARGV[2],
                    timestamp=tonumber(ARGV[3])}))
            if id > tonumber(ARGV[4]) then
                local old = id - tonumber(ARGV[4])
                redis.call('HDEL', KEYS[1], 'event:' .. old .. ':type', 'event:' .. old .. ':data')
            end
            return 1
            """);
    private static final DefaultRedisScript<Long> STAGE_SCRIPT = script("""
            if redis.call('HGET', KEYS[1], 'status') ~= 'PROCESSING' then return 0 end
            if redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[8] then return 0 end
            local prefix = 'stage:' .. ARGV[1] .. ':'
            if redis.call('HGET', KEYS[1], prefix .. 'state') == 'COMPLETED'
                and ARGV[2] == 'RUNNING' then return 0 end
            redis.call('HSET', KEYS[1], prefix .. 'state', ARGV[2],
                prefix .. 'message', ARGV[3], prefix .. 'summary', ARGV[4],
                prefix .. 'updatedAt', ARGV[5], 'currentStage', ARGV[1])
            if ARGV[6] ~= '' then redis.call('HSET', KEYS[1], prefix .. 'weatherDays', ARGV[6]) end
            local stageSeq = redis.call('HINCRBY', KEYS[1], 'progressSeq', 1)
            local stages = {}
            for _, stageId in ipairs({'candidates', 'routes', 'logistics', 'stays', 'budget'}) do
                local p = 'stage:' .. stageId .. ':'
                table.insert(stages, {id=stageId,
                    state=redis.call('HGET', KEYS[1], p .. 'state') or 'PENDING',
                    message=redis.call('HGET', KEYS[1], p .. 'message') or '',
                    summary=redis.call('HGET', KEYS[1], p .. 'summary') or '',
                    updatedAt=tonumber(redis.call('HGET', KEYS[1], p .. 'updatedAt') or '0'),
                    weatherDays=cjson.decode(redis.call('HGET', KEYS[1], p .. 'weatherDays') or '[]')})
            end
            local id = redis.call('HINCRBY', KEYS[1], 'eventSeq', 1)
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'snapshot',
                'event:' .. id .. ':data', cjson.encode({seq=stageSeq,
                    currentStage=ARGV[1], stages=stages}))
            if id > tonumber(ARGV[7]) then
                local old = id - tonumber(ARGV[7])
                redis.call('HDEL', KEYS[1], 'event:' .. old .. ':type', 'event:' .. old .. ':data')
            end
            return stageSeq
            """);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final String workerId = UUID.randomUUID().toString();

    public RedisPlanTaskStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public String submitTask(Long userId, UserPlanDTO userPlan) {
        heartbeat();
        String taskId = UUID.randomUUID().toString();
        Long created = redisTemplate.execute(CREATE_SCRIPT, List.of(key(taskId)), taskId,
                userId.toString(), toJson(userPlan), Long.toString(System.currentTimeMillis()),
                workerId, Long.toString(ACTIVE_TTL.toMillis()));
        if (Long.valueOf(0).equals(created)) throw new IllegalArgumentException("已有正在执行的行程，请等待完成或取消");
        if (!Long.valueOf(1).equals(created)) {
            throw new IllegalStateException("创建行程规划任务失败");
        }
        return taskId;
    }

    /** 不存在或已过期时返回 null。返回值是快照，修改它不会写回 Redis。 */
    public AgentTask getTask(String taskId) {
        Map<Object, Object> fields = redisTemplate.opsForHash().entries(key(taskId));
        if (fields.isEmpty()) {
            return null;
        }
        AgentTask task = new AgentTask();
        task.setTaskId((String) fields.get("taskId"));
        task.setUserId(Long.valueOf((String) fields.get("userId")));
        task.setUserPlan(fromJson((String) fields.get("userPlan"), UserPlanDTO.class));
        task.setStatus(TaskStatus.valueOf((String) fields.get("status")));
        if (fields.containsKey("result")) {
            task.setResult(fromJson((String) fields.get("result"), TravelItineraryVO.class));
        }
        return task;
    }

    public boolean startTask(String taskId) {
        return Long.valueOf(1).equals(redisTemplate.execute(START_SCRIPT, List.of(key(taskId)),
                Long.toString(ACTIVE_TTL.toMillis()), workerId));
    }

    public boolean completeTask(String taskId, TravelItineraryVO result) {
        return Long.valueOf(1).equals(redisTemplate.execute(COMPLETE_SCRIPT, List.of(key(taskId)),
                toJson(result), Long.toString(FINISHED_TTL.toMillis()),
                Integer.toString(EVENT_HISTORY_LIMIT), workerId));
    }

    public boolean failTask(String taskId) {
        return failTask(taskId, "行程规划失败或任务已过期");
    }

    public boolean failTask(String taskId, String message) {
        return Long.valueOf(1).equals(redisTemplate.execute(FAIL_SCRIPT, List.of(key(taskId)),
                Long.toString(FINISHED_TTL.toMillis()), message,
                Integer.toString(EVENT_HISTORY_LIMIT), workerId, ""));
    }

    public boolean updateProgress(String taskId, String node, String message, long timestamp) {
        return Long.valueOf(1).equals(redisTemplate.execute(PROGRESS_SCRIPT, List.of(key(taskId)),
                node, message, Long.toString(timestamp), Integer.toString(EVENT_HISTORY_LIMIT)));
    }

    /** 供新建立的 SSE 连接补收最近一次节点进度。 */
    public TaskProgress getProgress(String taskId) {
        List<Object> fields = redisTemplate.opsForHash().multiGet(key(taskId),
                List.of("progressNode", "progressMessage", "progressAt"));
        if (fields == null || fields.size() != 3 || fields.get(0) == null
                || fields.get(1) == null || fields.get(2) == null) {
            return null;
        }
        return new TaskProgress((String) fields.get(0), (String) fields.get(1),
                Long.parseLong((String) fields.get(2)));
    }

    public record TaskProgress(String node, String message, long timestamp) {}

    public long updateStage(String taskId, String stageId, String state, String message, String summary) {
        if (!STAGE_IDS.contains(stageId)) {
            throw new IllegalArgumentException("未知规划阶段：" + stageId);
        }
        Long seq = redisTemplate.execute(STAGE_SCRIPT, List.of(key(taskId)), stageId, state,
                message, summary, Long.toString(System.currentTimeMillis()), "",
                Integer.toString(EVENT_HISTORY_LIMIT), workerId);
        return seq == null ? 0 : seq;
    }

    /** 天气阶段同时持久化逐日预览；后续路程进度更新不会覆盖它。 */
    public long updateWeatherStage(String taskId, String message, String summary, List<WeatherPreview> days) {
        Long seq = redisTemplate.execute(STAGE_SCRIPT, List.of(key(taskId)), "logistics", "RUNNING",
                message, summary, Long.toString(System.currentTimeMillis()), toJson(days),
                Integer.toString(EVENT_HISTORY_LIMIT), workerId);
        return seq == null ? 0 : seq;
    }

    /** 返回完整阶段快照，供刷新或断线重连时恢复页面。 */
    public StageSnapshot getStageSnapshot(String taskId) {
        Map<Object, Object> fields = redisTemplate.opsForHash().entries(key(taskId));
        if (fields.isEmpty()) return null;
        return stageSnapshot(fields);
    }

    private StageSnapshot stageSnapshot(Map<Object, Object> fields) {
        List<StageState> stages = STAGE_IDS.stream().map(id -> {
            String prefix = "stage:" + id + ":";
            return new StageState(id,
                    (String) fields.getOrDefault(prefix + "state", "PENDING"),
                    (String) fields.getOrDefault(prefix + "message", ""),
                    (String) fields.getOrDefault(prefix + "summary", ""),
                    Long.parseLong((String) fields.getOrDefault(prefix + "updatedAt", "0")),
                    fields.containsKey(prefix + "weatherDays")
                            ? Arrays.asList(fromJson((String) fields.get(prefix + "weatherDays"), WeatherPreview[].class))
                            : List.of());
        }).toList();
        return new StageSnapshot(Long.parseLong((String) fields.getOrDefault("progressSeq", "0")),
                (String) fields.getOrDefault("currentStage", "candidates"), stages);
    }

    /** 同一次 Redis 读取中的任务状态、快照与最新事件 ID，供初次订阅建立基线。 */
    public ReplayState getReplayState(String taskId) {
        Map<Object, Object> fields = redisTemplate.opsForHash().entries(key(taskId));
        if (fields.isEmpty()) return null;
        long lastId = Long.parseLong((String) fields.getOrDefault("eventSeq", "0"));
        TravelItineraryVO result = fields.containsKey("result")
                ? fromJson((String) fields.get("result"), TravelItineraryVO.class) : null;
        return new ReplayState(lastId, Math.max(1, lastId - EVENT_HISTORY_LIMIT + 1),
                TaskStatus.valueOf((String) fields.get("status")), stageSnapshot(fields), result,
                (String) fields.getOrDefault("failureMessage", "行程规划失败或任务已过期"));
    }

    /** 按 ID 顺序读取事件；游标落在已淘汰的历史之前时由调用方发送当前快照。 */
    public EventBatch getEventsAfter(String taskId, long afterId, int limit) {
        List<Object> metadata = redisTemplate.opsForHash().multiGet(key(taskId), List.of("eventSeq", "status"));
        if (metadata == null || metadata.size() != 2 || metadata.get(1) == null) return null;
        long lastId = metadata.get(0) == null ? 0 : Long.parseLong((String) metadata.get(0));
        long firstId = Math.max(1, lastId - EVENT_HISTORY_LIMIT + 1);
        if (afterId < firstId - 1) return new EventBatch(firstId, lastId, true, List.of());
        long endId = Math.min(lastId, afterId + limit);
        if (endId <= afterId) return new EventBatch(firstId, lastId, false, List.of());
        List<Object> names = new ArrayList<>();
        for (long id = afterId + 1; id <= endId; id++) {
            names.add("event:" + id + ":type");
            names.add("event:" + id + ":data");
        }
        List<Object> values = redisTemplate.opsForHash().multiGet(key(taskId), names);
        if (values == null || values.size() != names.size()) {
            return new EventBatch(firstId, lastId, true, List.of());
        }
        List<TaskEvent> events = new ArrayList<>();
        for (int index = 0; index < values.size(); index += 2) {
            if (values.get(index) == null || values.get(index + 1) == null) {
                return new EventBatch(firstId, lastId, true, List.of());
            }
            events.add(new TaskEvent(afterId + index / 2 + 1,
                    (String) values.get(index), (String) values.get(index + 1)));
        }
        return new EventBatch(firstId, lastId, false, events);
    }

    public record ReplayState(long lastId, long firstId, TaskStatus status,
                              StageSnapshot snapshot, TravelItineraryVO result, String failureMessage) {
        public ReplayState(long lastId, long firstId, TaskStatus status,
                           StageSnapshot snapshot, TravelItineraryVO result) {
            this(lastId, firstId, status, snapshot, result, "行程规划失败或任务已过期");
        }
    }
    public record TaskEvent(long id, String type, String data) {}
    public record EventBatch(long firstId, long lastId, boolean historyExpired, List<TaskEvent> events) {}

    public record WeatherPreview(int day, String weather, String temperature) {}
    public record StageState(String id, String state, String message, String summary,
                             long updatedAt, List<WeatherPreview> weatherDays) {}
    public record StageSnapshot(long seq, String currentStage, List<StageState> stages) {}

    /** 执行器拒绝任务后立即删除 PENDING 记录。 */
    public void removeTask(String taskId) {
        failTask(taskId, "排队失败");
        redisTemplate.delete(key(taskId));
    }

    public boolean cancel(String taskId, Long userId) {
        return Long.valueOf(1).equals(redisTemplate.execute(FAIL_SCRIPT, List.of(key(taskId)),
                Long.toString(FINISHED_TTL.toMillis()), "已取消规划", Integer.toString(EVENT_HISTORY_LIMIT),
                "cancel", userId.toString()));
    }

    public record Checkpoint(int next, String summary,
                             List<AttractionInfoVO> attractions,
                             List<HotelInfoVO> hotels, TravelItineraryVO itinerary) {}

    private static final DefaultRedisScript<Long> SAVE = script("""
            if redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[1]
                or redis.call('HGET', KEYS[1], 'status') ~= 'PROCESSING' then return 0 end
            redis.call('HSET', KEYS[1], 'checkpoint', ARGV[2])
            if ARGV[3] == 'true' then redis.call('HSET', KEYS[1], 'saving', '1') end
            return 1
            """);

    public void checkpoint(String id, Checkpoint snapshot, boolean saving) {
        if (!Long.valueOf(1).equals(redisTemplate.execute(SAVE, List.of(key(id)), workerId,
                toJson(snapshot), Boolean.toString(saving)))) {
            throw new CancellationException("任务已取消或已被接管");
        }
    }

    public Checkpoint restore(String id) {
        String payload = (String) redisTemplate.opsForHash().get(key(id), "checkpoint");
        return payload == null ? null : fromJson(payload, Checkpoint.class);
    }

    // 只有旧进程心跳过期，或明确交还任务，才允许接管。领取和增加重试计数原子完成。
    private static final DefaultRedisScript<Long> RECLAIM = script("""
            local owner = redis.call('HGET', KEYS[1], 'workerId')
            if not owner then redis.call('ZREM', 'plan:active', ARGV[1]) return 0 end
            local status = redis.call('HGET', KEYS[1], 'status')
            if status ~= 'PENDING' and status ~= 'PROCESSING' then return 0 end
            redis.call('ZADD', 'plan:active', ARGV[3], ARGV[1])
            local timedOut = tonumber(ARGV[3]) - tonumber(redis.call('HGET', KEYS[1], 'createdAt')) > 300000
            if (not timedOut or redis.call('HEXISTS', KEYS[1], 'saving') == 1)
                and redis.call('EXISTS', 'task:plan:worker:' .. owner) == 1 then return 0 end
            redis.call('HSET', KEYS[1], 'workerId', ARGV[2], 'status', 'PENDING')
            local attempts = redis.call('HINCRBY', KEYS[1], 'recoveries', 1)
            if attempts > 2 or (timedOut and redis.call('HEXISTS', KEYS[1], 'saving') == 0) then return -1 end
            return 1
            """);

    public Set<String> dueTasks() {
        return redisTemplate.opsForZSet().rangeByScore(ACTIVE, 0, System.currentTimeMillis() - 15000, 0, 100);
    }

    public boolean reclaim(String id) {
        Long result = redisTemplate.execute(RECLAIM, List.of(key(id)), id, workerId,
                Long.toString(System.currentTimeMillis()));
        if (Long.valueOf(-1).equals(result)) failTask(id, "规划超时或超过恢复次数，请重新提交");
        return Long.valueOf(1).equals(result);
    }

    public void defer(String id) {
        redisTemplate.execute(script("""
                if redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[1]
                    or redis.call('HGET', KEYS[1], 'status') ~= 'PROCESSING' then return 0 end
                redis.call('HSET', KEYS[1], 'workerId', 'retry')
                return 1
                """), List.of(key(id)), workerId);
    }

    /** 运行中任务的执行进程心跳；进程退出后心跳自动过期。 */
    @Scheduled(fixedDelay = 15_000)
    public void heartbeat() {
        redisTemplate.opsForValue().set(WORKER_KEY_PREFIX + workerId, "1", WORKER_TTL);
    }

    @PreDestroy
    public void stopHeartbeat() {
        redisTemplate.delete(WORKER_KEY_PREFIX + workerId);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化行程规划任务失败", e);
        }
    }

    private <T> T fromJson(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("反序列化行程规划任务失败", e);
        }
    }

    private static String key(String taskId) {
        return KEY_PREFIX + taskId;
    }

    private static DefaultRedisScript<Long> script(String source) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(source);
        script.setResultType(Long.class);
        return script;
    }
}
