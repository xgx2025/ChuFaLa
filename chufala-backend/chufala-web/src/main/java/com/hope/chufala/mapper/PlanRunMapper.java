package com.hope.chufala.mapper;

import com.hope.chufala.model.dto.budget.InteractivePlan.Status;
import org.apache.ibatis.annotations.*;

import java.util.List;

/** 仅访问交互规划表。每个任务的写入以任务行锁为起点。 */
@Mapper
public interface PlanRunMapper {
    final class Run {
        public String taskId;
        public long userId;
        public String createRequestId;
        public String requestDigest;
        public String workflowVersion;
        public int schemaVersion;
        public String graphRevision;
        public String destination;
        public long departureEnd;
        public String planJson;
        public Status status;
        public String step;
        public int epoch;
        public String workerId;
        public String pythonBinding;
        public Long leaseUntil;
        public String currentOperationId;
        public int draftVersion;
        public String interactionId;
        public int revisionCount;
        public int refreshCount;
        public int graphGeneration;
        public String threadId;
        public String checkpointId;
        public String snapshotDigest;
        public long eventSeq;
        public String publicJson;
        public long activeMs;
        public Long activeSince;
        public Long deadline;
        public long waitedMs;
        public Long waitingSince;
        public Long expiresAt;
        public String frozenDigest;
        public Long planId;
        public long createdAt;
        public long updatedAt;
    }

    record Gate(long revision, String pendingTaskId) {}
    record Receipt(String id, String action, String digest, String json) {}
    record Work(String id, String action, String digest, String parent, String input, String phase,
                String resultDigest, int retries, Long nextCheckAt) {}
    record Card(String interruptId, String optionsJson, long expiresAt) {}
    record Summary(String taskId, String destination, long updatedAt, Status status, Long expiresAt) {}
    record Key(long userId, String taskId) {}

    // 锁等待可能跨过截止点，取得行锁后用独立语句取时间，禁用 MyBatis 会话缓存。
    @Select("SELECT FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    long now();

    @Insert("INSERT INTO plan_run_admission(user_id) VALUES(#{user}) ON DUPLICATE KEY UPDATE user_id=user_id")
    void serialize(long user);

    @Select("SELECT revision,pending_task_id FROM plan_run_admission WHERE user_id=#{user}")
    Gate gate(long user);

    @Update("""
            UPDATE plan_run_admission SET pending_task_id=#{id},revision=revision+1
            WHERE user_id=#{user} AND pending_task_id IS NULL
            """)
    int reserve(@Param("user") long user, @Param("id") String id);

    @Update("UPDATE plan_run_admission SET pending_task_id=NULL WHERE user_id=#{user} AND pending_task_id=#{id}")
    int release(@Param("user") long user, @Param("id") String id);

    @Select("SELECT task_id FROM plan_run WHERE active_user_id=#{user}")
    String active(long user);

    @Select("SELECT * FROM plan_run WHERE user_id=#{user} AND create_request_id=#{request}")
    Run created(@Param("user") long user, @Param("request") String request);

    @Select("SELECT * FROM plan_run WHERE user_id=#{user} AND task_id=#{task} FOR UPDATE")
    Run lock(@Param("user") long user, @Param("task") String task);

    @Insert("""
            INSERT INTO plan_run(
            task_id,user_id,create_request_id,request_digest,workflow_version,
            schema_version,graph_revision,destination,departure_end,plan_json,
            status,step,epoch,worker_id,python_binding,
            lease_until,current_operation_id,draft_version,interaction_id,revision_count,
            refresh_count,graph_generation,thread_id,checkpoint_id,snapshot_digest,
            event_seq,public_json,active_ms,active_since,deadline,
            waited_ms,waiting_since,expires_at,frozen_digest,plan_id,
            created_at,updated_at)
            VALUES(
            #{taskId},#{userId},#{createRequestId},#{requestDigest},#{workflowVersion},
            #{schemaVersion},#{graphRevision},#{destination},#{departureEnd},#{planJson},
            #{status},#{step},#{epoch},#{workerId},#{pythonBinding},
            #{leaseUntil},#{currentOperationId},#{draftVersion},#{interactionId},#{revisionCount},
            #{refreshCount},#{graphGeneration},#{threadId},#{checkpointId},#{snapshotDigest},
            #{eventSeq},#{publicJson},#{activeMs},#{activeSince},#{deadline},
            #{waitedMs},#{waitingSince},#{expiresAt},#{frozenDigest},#{planId},
            #{createdAt},#{updatedAt})
            """)
    void insert(Run run);

    @Update("""
            UPDATE plan_run SET
            status=#{status},step=#{step},epoch=#{epoch},
            worker_id=#{workerId},python_binding=#{pythonBinding},lease_until=#{leaseUntil},
            current_operation_id=#{currentOperationId},draft_version=#{draftVersion},interaction_id=#{interactionId},
            revision_count=#{revisionCount},refresh_count=#{refreshCount},graph_generation=#{graphGeneration},
            thread_id=#{threadId},checkpoint_id=#{checkpointId},snapshot_digest=#{snapshotDigest},
            event_seq=#{eventSeq},public_json=#{publicJson},active_ms=#{activeMs},
            active_since=#{activeSince},deadline=#{deadline},waited_ms=#{waitedMs},
            waiting_since=#{waitingSince},expires_at=#{expiresAt},frozen_digest=#{frozenDigest},
            plan_id=#{planId},updated_at=#{updatedAt}
            WHERE task_id=#{taskId} AND user_id=#{userId}
            """)
    int update(Run run);

    @Insert("""
            INSERT INTO plan_run_snapshot(task_id,digest,payload) VALUES(#{task},#{digest},#{json})
            ON DUPLICATE KEY UPDATE digest=digest
            """)
    void archive(@Param("task") String task, @Param("digest") String digest, @Param("json") String json);

    @Select("SELECT payload FROM plan_run_snapshot WHERE task_id=#{task} AND digest=#{digest}")
    String input(@Param("task") String task, @Param("digest") String digest);

    @Insert("""
            INSERT INTO plan_run_operation(operation_id,task_id,request_id,logical_key,action,request_digest,
                input_digest,parent_json,input_json,phase,receipt_json)
            VALUES(#{w.id},#{task},#{request},#{key},#{w.action},#{digest},#{w.digest},#{w.parent},
                #{w.input},#{w.phase},#{receipt})
            """)
    void operation(@Param("task") String task, @Param("w") Work work, @Param("key") String key,
                   @Param("request") String request, @Param("digest") String digest, @Param("receipt") String receipt);

    @Select("""
            SELECT operation_id,action,request_digest,receipt_json FROM plan_run_operation
            WHERE task_id=#{task} AND request_id=#{request}
            """)
    Receipt receipt(@Param("task") String task, @Param("request") String request);

    @Select("""
            SELECT operation_id,action,input_digest,parent_json,input_json,phase,result_digest,retries,next_check_at
            FROM plan_run_operation WHERE task_id=#{task} AND operation_id=#{id}
            """)
    Work work(@Param("task") String task, @Param("id") String id);

    @Select("SELECT checked_json FROM plan_run_operation WHERE operation_id=#{id}")
    String evidence(String id);

    @Update("""
            UPDATE plan_run_operation SET input_json=#{input},input_digest=#{digest}
            WHERE operation_id=#{id} AND action='STEP' AND phase IN ('RUNNING','INSPECT')
            AND JSON_EXTRACT(input_json,'$.request') IS NULL
            """)
    int freezeStep(@Param("id") String id, @Param("input") String input, @Param("digest") String digest);

    record StepRecord(String id, String digest, String input, String result) {}

    @Select("""
            SELECT operation_id,input_digest,input_json,result_json FROM plan_run_operation
            WHERE task_id=#{task} AND action='STEP' AND JSON_EXTRACT(input_json,'$.request') IS NOT NULL
            """)
    List<StepRecord> frozenSteps(String task);

    @Select("SELECT result_json FROM plan_run_operation WHERE task_id=#{task} AND operation_id=#{id} AND phase='DONE'")
    String result(@Param("task") String task, @Param("id") String id);

    @Select("SELECT id FROM plan_history WHERE task_id=#{task} AND user_id=#{user} FOR UPDATE")
    Long history(@Param("task") String task, @Param("user") long user);

    @Update("""
            UPDATE plan_run_operation SET phase='CHECKED',checked_json=#{proof},input_digest=#{digest}
            WHERE operation_id=#{id} AND phase='RUNNING' AND checked_json IS NULL
            """)
    int checked(@Param("id") String id, @Param("proof") String proof, @Param("digest") String digest);

    @Update("""
            UPDATE plan_run_operation SET phase='REVIEW',review_attempts=review_attempts+1,next_check_at=#{next}
            WHERE operation_id=#{id} AND phase='RUNNING' AND checked_json IS NULL AND review_attempts<2
            """)
    int reviewLater(@Param("id") String id, @Param("next") long next);

    @Update("""
            UPDATE plan_run_operation SET phase=#{phase},retries=#{retries},next_check_at=#{next}
            WHERE operation_id=#{id} AND result_digest IS NULL
            """)
    int phase(@Param("id") String id, @Param("phase") String phase, @Param("retries") int retries,
              @Param("next") Long next);

    @Update("""
            UPDATE plan_run_operation SET phase=#{phase},result_digest=#{digest},result_json=#{json},next_check_at=NULL
            WHERE operation_id=#{id} AND phase IN ('RUNNING','CHECKED') AND result_digest IS NULL
            """)
    int finish(@Param("id") String id, @Param("phase") String phase, @Param("digest") String digest,
               @Param("json") String json);

    @Select("SELECT result_json FROM plan_run_operation WHERE task_id=#{task} AND action='STEP' AND phase='DONE'")
    List<String> steps(String task);

    @Insert("""
            INSERT INTO plan_run_draft(task_id,draft_version,parent_version,source_operation_id,source_kind,
                snapshot_digest,content_digest,draft_json,created_at)
            VALUES(#{r.taskId},#{r.draftVersion},#{r.draftVersion}-1,#{r.currentOperationId},#{kind},
                #{r.snapshotDigest},#{digest},#{json},#{now})
            """)
    void appendDraft(@Param("r") Run run, @Param("kind") String kind, @Param("digest") String digest,
               @Param("json") String json, @Param("now") long now);

    @Select("SELECT draft_json FROM plan_run_draft WHERE task_id=#{taskId} AND draft_version=#{draftVersion}")
    String draft(Run run);

    @Insert("""
            INSERT INTO plan_run_interaction(interaction_id,task_id,base_draft_version,reason,options_json,
                interrupt_id,expires_at,status)
            VALUES(#{r.interactionId},#{r.taskId},#{r.draftVersion},#{reason},#{options},#{interrupt},#{r.expiresAt},'OPEN')
            """)
    void open(@Param("r") Run run, @Param("reason") String reason,
              @Param("options") String options, @Param("interrupt") String interrupt);

    @Select("""
            SELECT interrupt_id,options_json,expires_at FROM plan_run_interaction WHERE task_id=#{taskId}
            AND interaction_id=#{interactionId} AND base_draft_version=#{draftVersion} AND status='OPEN' FOR UPDATE
            """)
    Card card(Run run);

    @Update("""
            UPDATE plan_run_interaction SET status=#{status},consumed_operation_id=#{operation}
            WHERE task_id=#{r.taskId} AND interaction_id=#{r.interactionId} AND status='OPEN'
            AND base_draft_version=#{r.draftVersion} AND expires_at=#{r.expiresAt}
            """)
    int close(@Param("r") Run run, @Param("status") String status, @Param("operation") String operation);

    @Update("""
            UPDATE plan_run_interaction SET status='INVALIDATED'
            WHERE task_id=#{task} AND consumed_operation_id=#{operation} AND status='CONSUMED'
            """)
    int invalidate(@Param("task") String task, @Param("operation") String operation);

    @Insert("""
            INSERT INTO plan_run_event(task_id,seq,operation_id,event_kind,ordinal,payload,created_at)
            VALUES(#{r.taskId},#{r.eventSeq},#{id},#{kind},#{ordinal},#{payload},#{r.updatedAt})
            """)
    void event(@Param("r") Run run, @Param("id") String operation, @Param("kind") String kind,
               @Param("ordinal") int ordinal, @Param("payload") String payload);

    @Select("""
            SELECT payload FROM plan_run_event WHERE task_id=#{task} AND seq>#{after} AND seq<=#{last}
              AND deliverable ORDER BY seq LIMIT 512
            """)
    List<String> events(@Param("task") String task, @Param("after") long after, @Param("last") long last);

    @Select("""
            <script>
            SELECT task_id,destination,updated_at,status,expires_at FROM plan_run WHERE user_id=#{user}
            <if test='request != null'>AND create_request_id=#{request}</if>
            <if test='updated != null'>AND (updated_at,task_id) &lt; (#{updated},#{task})</if>
            ORDER BY updated_at DESC,task_id DESC LIMIT #{limit}
            </script>
            """)
    List<Summary> list(@Param("user") long user, @Param("request") String request, @Param("updated") Long updated,
                       @Param("task") String task, @Param("limit") int limit);

    @Select("""
            SELECT user_id,task_id FROM plan_run WHERE status IN ('WAITING_CHOICE','WAITING_FINAL')
            AND workflow_version='budget-lg-v1' AND schema_version=2 AND graph_revision='budget-pilot-2'
            AND expires_at<=#{now} ORDER BY expires_at,task_id LIMIT #{limit}
            """)
    List<Key> expired(@Param("now") long now, @Param("limit") int limit);

    @Select("""
            SELECT user_id,task_id FROM plan_run WHERE workflow_version='budget-lg-v1'
            AND schema_version=2 AND graph_revision='budget-pilot-2'
            AND (status='QUEUED' OR (status='RUNNING' AND lease_until<=#{now})
            OR (status='RECONCILING' AND EXISTS (SELECT 1 FROM plan_run_operation o
                WHERE o.operation_id=plan_run.current_operation_id AND o.phase='REVIEW' AND o.next_check_at<=#{now})))
            ORDER BY updated_at,task_id LIMIT #{limit}
            """)
    List<Key> queue(@Param("now") long now, @Param("limit") int limit);

    record Seal(long userId, String taskId, int epoch, String frozenDigest) {}

    @Select("""
            SELECT user_id,task_id,epoch,frozen_digest FROM plan_run WHERE status='SAVING'
            AND workflow_version='budget-lg-v1' AND schema_version=2 AND graph_revision='budget-pilot-2'
            ORDER BY updated_at,task_id LIMIT #{limit}
            """)
    List<Seal> saving(int limit);
}
