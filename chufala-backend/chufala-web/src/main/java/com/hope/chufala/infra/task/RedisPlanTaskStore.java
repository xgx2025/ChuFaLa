package com.hope.chufala.infra.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.agent.AgentTask;
import com.hope.chufala.agent.PlanExecution;
import com.hope.chufala.agent.PlanStep;
import com.hope.chufala.agent.TaskStatus;
import com.hope.chufala.agent.TravelPlanState;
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
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.Lifecycle;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Redis 中的行程规划任务。每个任务占用一个带过期时间的 Hash。 */
@Component
@Slf4j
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
                'workerId', ARGV[5], 'attempt', '1', 'engine', ARGV[7], 'workflowVersion', ARGV[8],
                'schemaVersion', '1', 'step', 'FetchCandidates')
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            return 1
            """);
    private static final String RELEASE = """
            redis.call('ZREM', 'plan:active', redis.call('HGET', KEYS[1], 'taskId'))
            local user = 'plan:user:' .. redis.call('HGET', KEYS[1], 'userId')
            if redis.call('GET', user) == redis.call('HGET', KEYS[1], 'taskId') then redis.call('DEL', user) end
            """;
    // 在任何版本相关的写操作之前验证身份，不能让旧任务进入超时结算。
    private static final String VERSION = """
            local function field(k) return redis.call('HGET', KEYS[1], k) end
            local function supported()
                return field('engine') == 'python' and field('workflowVersion') == 'python-v2'
                    and field('schemaVersion') == '1'
            end
            """;
    private static final String OWNER = VERSION + """
            local function owns()
                return supported() and field('workerId') == ARGV[1] and field('userId') == ARGV[2]
                    and field('attempt') == ARGV[3] and field('step') == ARGV[4]
            end
            """;
    private static final String CURRENT = OWNER + """
            if not owns() or field('status') ~= 'PROCESSING' then return 0 end
            """;
    private static final DefaultRedisScript<Long> START_SCRIPT = script(OWNER + """
            if not owns() or field('status') ~= 'PENDING' then return 0 end
            redis.call('HSET', KEYS[1], 'status', 'PROCESSING', 'step', ARGV[4])
            return 1
            """);
    private static final DefaultRedisScript<Long> COMPLETE_SCRIPT = script(CURRENT + """
            if not field('saving') or field('step') ~= 'Save' then return 0 end
            """ + RELEASE + """
            redis.call('HDEL', KEYS[1], 'checkpoint')
            redis.call('HSET', KEYS[1], 'status', 'COMPLETED', 'result', ARGV[5])
            local id = redis.call('HINCRBY', KEYS[1], 'eventSeq', 1)
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'complete',
                'event:' .. id .. ':data', '')
            if id > tonumber(ARGV[7]) then
                local old = id - tonumber(ARGV[7])
                redis.call('HDEL', KEYS[1], 'event:' .. old .. ':type', 'event:' .. old .. ':data')
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            return 1
            """);
    private static final String FAILURE = RELEASE + """
            redis.call('HDEL', KEYS[1], 'checkpoint')
            redis.call('HSET', KEYS[1], 'status', 'FAILED', 'failureMessage', ARGV[6])
            local currentStage = redis.call('HGET', KEYS[1], 'currentStage')
            if currentStage then
                redis.call('HSET', KEYS[1], 'stage:' .. currentStage .. ':state', 'FAILED')
                redis.call('HINCRBY', KEYS[1], 'progressSeq', 1)
            end
            redis.call('HDEL', KEYS[1], 'result')
            local id = redis.call('HINCRBY', KEYS[1], 'eventSeq', 1)
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'failed',
                'event:' .. id .. ':data', ARGV[6])
            if id > tonumber(ARGV[7]) then
                local old = id - tonumber(ARGV[7])
                redis.call('HDEL', KEYS[1], 'event:' .. old .. ':type', 'event:' .. old .. ':data')
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[5])
            return 1
            """;
    private static final DefaultRedisScript<Long> FAIL_SCRIPT = script(OWNER + """
            if field('status') ~= 'PENDING' and field('status') ~= 'PROCESSING' then return 0 end
            if field('saving') then return 0 end
            if ARGV[1] == 'cancel' then
                if not supported() or field('userId') ~= ARGV[2] then return 0 end
            elseif not owns() then return 0 end
            """ + FAILURE);

    private static final String RUNNING = CURRENT + """
            if field('saving') then return 0 end
            local now = redis.call('TIME')
            if now[1]*1000 + math.floor(now[2]/1000) >= tonumber(field('createdAt')) + 300000 then return 0 end
            """;
    private static final DefaultRedisScript<Long> CHECK = script(RUNNING + "return 1");
    private static final DefaultRedisScript<String> BIND = new DefaultRedisScript<>(OWNER + """
            if not owns() or field('status') ~= 'PROCESSING' or field('saving') then return nil end
            local name = 'pythonOwner:' .. ARGV[3]
            redis.call('HSETNX', KEYS[1], name, ARGV[5])
            return field(name)
            """, String.class);

    /** 只保存别名和进程标识。取消后保留原批次绑定供任一 Java 实例发送停止信号。 */
    public String bindPython(PlanExecution run, String candidate) {
        String value = redisTemplate.execute(BIND, List.of(key(run.id())), workerId,
                run.userId().toString(), Integer.toString(run.attempt()), run.step(), candidate);
        if (value == null) throw new CancellationException("执行批次不可绑定");
        return value;
    }

    public String pythonOwner(PlanExecution run) {
        return (String) redisTemplate.opsForHash().get(key(run.id()), "pythonOwner:" + run.attempt());
    }
    private static final DefaultRedisScript<Long> STAGE_SCRIPT = script(RUNNING + """
            local prefix = 'stage:' .. ARGV[5] .. ':'
            if ARGV[12] ~= '' then
                redis.call('HSET', KEYS[1], 'checkpoint', ARGV[12], 'step', ARGV[13])
                if ARGV[13] == 'Save' then redis.call('HSET', KEYS[1], 'saving', '1') end
            end
            redis.call('HSET', KEYS[1], prefix .. 'state', ARGV[6],
                prefix .. 'message', ARGV[7], prefix .. 'summary', ARGV[8],
                prefix .. 'updatedAt', ARGV[9], 'currentStage', ARGV[5])
            if ARGV[10] ~= '' then redis.call('HSET', KEYS[1], prefix .. 'weatherDays', ARGV[10]) end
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
            -- Redis cjson 把空数组编码为对象。对外保持 weatherDays 为数组。
            local payload = cjson.encode({seq=stageSeq, currentStage=ARGV[5], stages=stages})
            payload = string.gsub(payload, '"weatherDays":{}', '"weatherDays":[]')
            redis.call('HSET', KEYS[1], 'event:' .. id .. ':type', 'snapshot',
                'event:' .. id .. ':data', payload)
            if id > tonumber(ARGV[11]) then
                local old = id - tonumber(ARGV[11])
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
        return submitReserved(userId, userPlan, UUID.randomUUID().toString());
    }

    public boolean hasActivePlan(long userId) {
        Boolean present = redisTemplate.hasKey("plan:user:" + userId);
        if (present == null) throw new IllegalStateException("无法确认普通规划占用");
        return present;
    }

    public static final class AlreadyActive extends IllegalArgumentException {
        public AlreadyActive() { super("已有正在执行的行程，请等待完成或取消"); }
    }

    public String submitReserved(Long userId, UserPlanDTO userPlan, String taskId) {
        String engine = "python";
        String workflow = "python-v2";
        heartbeat();
        Long created = redisTemplate.execute(CREATE_SCRIPT, List.of(key(taskId)), taskId,
                userId.toString(), toJson(userPlan), Long.toString(System.currentTimeMillis()),
                workerId, Long.toString(ACTIVE_TTL.toMillis()), engine, workflow);
        if (Long.valueOf(0).equals(created)) throw new AlreadyActive();
        if (!Long.valueOf(1).equals(created)) {
            throw new IllegalStateException("创建行程规划任务失败");
        }
        log.info("planning_route taskId={} engine={} workflow={}", taskId, engine, workflow);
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
        task.setCreatedAt(Long.parseLong((String) fields.getOrDefault("createdAt", "0")));
        task.setAttempt(Integer.parseInt((String) fields.getOrDefault("attempt", "1")));
        task.setSaving(fields.containsKey("saving"));
        boolean legacy = !fields.containsKey("engine") && !fields.containsKey("workflowVersion")
                && !fields.containsKey("schemaVersion");
        if (legacy) {
            task.setWorkflowVersion("java-legacy");
            task.setEngine("java");
            task.setSchemaVersion(0);
        } else {
            task.setEngine((String) fields.getOrDefault("engine", ""));
            task.setWorkflowVersion((String) fields.getOrDefault("workflowVersion", ""));
            task.setSchemaVersion(Integer.parseInt((String) fields.getOrDefault("schemaVersion", "0")));
        }
        if (fields.containsKey("step")) task.setStep((String) fields.get("step"));
        if (fields.containsKey("result")) {
            task.setResult(fromJson((String) fields.get("result"), TravelItineraryVO.class));
        }
        return task;
    }

    private static final String FINISHED = Long.toString(FINISHED_TTL.toMillis());
    private static final String LIMIT = Integer.toString(EVENT_HISTORY_LIMIT);

    private boolean execute(DefaultRedisScript<Long> script, PlanExecution run, String... data) {
        var args = new ArrayList<>(List.of(workerId, run.userId().toString(), Integer.toString(run.attempt()), run.step()));
        args.addAll(List.of(data));
        Long value = redisTemplate.execute(script, List.of(key(run.id())), args.toArray());
        return value != null && value > 0;
    }

    public boolean startTask(PlanExecution run) {
        return execute(START_SCRIPT, run);
    }

    public boolean completeTask(PlanExecution run, TravelItineraryVO result) {
        return execute(COMPLETE_SCRIPT, run, toJson(result), FINISHED, LIMIT);
    }

    public boolean failTask(PlanExecution run, String message) {
        return execute(FAIL_SCRIPT, run, FINISHED, message, LIMIT);
    }

    public void checkRunning(PlanExecution run) {
        if (!execute(CHECK, run)) throw new CancellationException("任务已结束、超时或已被接管");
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

    public void begin(PlanExecution run) {
        var step = PlanStep.valueOf(run.step());
        stage(run, "RUNNING", step.message, "", "", "", "");
    }

    private void stage(PlanExecution run, String status, String message, String summary, String weather,
                       String checkpoint, String next) {
        if (!execute(STAGE_SCRIPT, run, PlanStep.valueOf(run.step()).stage, status, message, summary,
                Long.toString(System.currentTimeMillis()), weather, LIMIT, checkpoint, next)) {
            throw new CancellationException("任务已结束、超时或已被接管");
        }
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

    public record WeatherPreview(int day, String weather, String temperature, String weatherSource,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
            List<String> weatherAttributions) {}
    public record StageState(String id, String state, String message, String summary,
                             long updatedAt, List<WeatherPreview> weatherDays) {}
    public record StageSnapshot(long seq, String currentStage, List<StageState> stages) {}

    /** 仅撤销本进程尚未开始的首次提交，避免误删已接管任务。 */
    public void removeTask(String id) {
        redisTemplate.execute(script(VERSION + """
                if not supported() or redis.call('HGET', KEYS[1], 'status') ~= 'PENDING'
                    or redis.call('HGET', KEYS[1], 'attempt') ~= '1'
                    or redis.call('HGET', KEYS[1], 'workerId') ~= ARGV[1] then return 0 end
                """ + RELEASE + """
                return redis.call('DEL', KEYS[1])
                """), List.of(key(id)), workerId);
    }

    public boolean cancel(String id, Long userId) {
        return Long.valueOf(1).equals(redisTemplate.execute(FAIL_SCRIPT, List.of(key(id)),
                "cancel", userId.toString(), "", "", FINISHED, "已取消规划", LIMIT));
    }

    public record Checkpoint(String workflowVersion, int schemaVersion, String nextStep, String summary,
                             List<AttractionInfoVO> attractions, List<HotelInfoVO> hotels, TravelItineraryVO itinerary,
                             TravelPlanState.Outlook outlook) {}

    public void checkpoint(PlanExecution run, AgentTask task, TravelPlanState state) {
        var step = PlanStep.valueOf(run.step());
        var next = step.next().name();
        var progress = step.progress(state);
        var snapshot = new Checkpoint(task.getWorkflowVersion(), task.getSchemaVersion(), next,
                state.masterPlan(), state.candidateAttractions(), state.candidateHotels(), state.itinerarySkeleton(), state.outlook());
        stage(run, step == PlanStep.WeatherInquiry ? "RUNNING" : "COMPLETED",
                progress.message(), progress.summary(), progress.weather() == null ? "" : toJson(progress.weather()),
                toJson(snapshot), next);
    }

    /** 入库前重新核对执行权。读取封存快照不会重新生成或覆盖数据。 */
    private static final DefaultRedisScript<String> FROZEN = new DefaultRedisScript<>(OWNER + """
            if owns() and field('status') == 'PROCESSING' and field('saving') and field('step') == 'Save'
                then return field('checkpoint') end
            return nil
            """, String.class);

    public Checkpoint frozen(PlanExecution run, AgentTask task) {
        String payload = redisTemplate.execute(FROZEN, List.of(key(run.id())), workerId,
                run.userId().toString(), Integer.toString(run.attempt()), run.step());
        if (payload == null) throw new CancellationException("保存快照不可用或已被接管");
        return decode(task, payload);
    }

    public Checkpoint restore(AgentTask task) {
        String payload = (String) redisTemplate.opsForHash().get(key(task.getTaskId()), "checkpoint");
        if (payload == null) {
            if (!"FetchCandidates".equals(task.getStep())) throw new IllegalStateException("检查点丢失");
            return null;
        }
        return decode(task, payload);
    }

    private Checkpoint decode(AgentTask task, String payload) {
        if (!task.executable()) throw new IllegalStateException("检查点版本不支持");
        var saved = fromJson(payload, Checkpoint.class);
        if (!task.getWorkflowVersion().equals(saved.workflowVersion()) || task.getSchemaVersion() != saved.schemaVersion()
                || !task.getStep().equals(saved.nextStep())) throw new IllegalStateException("检查点与任务版本不符");
        return saved;
    }

    // 同一进程也可能重新接管，故 workerId 不足以隔离旧回调。
    private static final DefaultRedisScript<Long> RECLAIM = script(VERSION + """
            if redis.call('EXISTS', KEYS[1]) == 0 then
                redis.call('ZREM', 'plan:active', ARGV[1]) return 0
            end
            if not supported() then
                local v = field('workflowVersion')
                if (not v and not field('engine') and not field('schemaVersion'))
                    or (field('schemaVersion') == '1' and ((field('engine') == 'java' and
                    (v == 'java-legacy' or v == 'java-v1' or v == 'java-select-v1'))
                    or (field('engine') == 'python' and v == 'python-v1'))) then return 0 end
                return -1
            end
            local owner = redis.call('HGET', KEYS[1], 'workerId')
            if not owner or field('taskId') ~= ARGV[1] then return -1 end
            local status = redis.call('HGET', KEYS[1], 'status')
            if status ~= 'PENDING' and status ~= 'PROCESSING' then return 0 end
            redis.call('ZADD', 'plan:active', ARGV[3], ARGV[1])
            local saving = redis.call('HEXISTS', KEYS[1], 'saving') == 1
            local timedOut = not saving and tonumber(ARGV[3]) - tonumber(redis.call('HGET', KEYS[1], 'createdAt')) >= 300000
            if not timedOut and redis.call('EXISTS', 'task:plan:worker:' .. owner) == 1 then return 0 end
            local count = tonumber(redis.call('HGET', KEYS[1], 'recoveries') or '0')
            if timedOut or count >= 2 then
            """ + FAILURE + """
            end
            redis.call('HSET', KEYS[1], 'workerId', ARGV[2], 'status', 'PENDING',
                'recoveries', count+1, 'attempt', count+2)
            return count+2
            """);

    public Set<String> dueTasks() {
        // 接管会改变分值。先按固定截止时间分页取完，再执行接管，避免旧版本占满第一页。
        long cutoff = System.currentTimeMillis() - 15000;
        var due = new java.util.LinkedHashSet<String>();
        for (long offset = 0; ; offset += 100) {
            var page = redisTemplate.opsForZSet().rangeByScore(ACTIVE, 0, cutoff, offset, 100);
            if (page == null) break;
            due.addAll(page);
            if (page.size() < 100) break;
        }
        return due;
    }

    public boolean reclaim(String id) {
        heartbeat();
        Long result = redisTemplate.execute(RECLAIM, List.of(key(id)), id, workerId,
                Long.toString(System.currentTimeMillis()), "", FINISHED, "规划超时或超过恢复次数，请重新提交", LIMIT);
        if (Long.valueOf(-1).equals(result)) log.warn("跳过未知规划版本或身份 taskId={}", id);
        return result != null && result >= 2;
    }

    public void defer(PlanExecution run) {
        execute(script(OWNER + """
                if not owns() or (field('status') ~= 'PROCESSING' and field('status') ~= 'PENDING') then return 0 end
                redis.call('HSET', KEYS[1], 'workerId', 'retry')
                return 1
                """), run);
    }

    /** 运行中任务的执行进程心跳；进程退出后心跳自动过期。 */
    @Scheduled(fixedDelay = 15_000)
    public void heartbeat() {
        redisTemplate.opsForValue().set(WORKER_KEY_PREFIX + workerId, "1", WORKER_TTL);
    }

    @PreDestroy
    public void stopHeartbeat() {
        // Boot 可能先停止 Lettuce 再销毁 Bean。此时保留最后一次心跳的 60 秒自然过期。
        if (redisTemplate.getConnectionFactory() instanceof Lifecycle factory && !factory.isRunning()) return;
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
