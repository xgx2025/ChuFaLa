-- 只读对账。仅统计本库，不查 Redis、图存储或正式历史内容，不自动释放占用。
SELECT status, COUNT(*) AS tasks, MIN(updated_at) AS oldest_update_ms
FROM plan_run GROUP BY status;

SELECT COUNT(*) AS unresolved_v2_admissions, MIN(updated_at) AS oldest_reservation
FROM plan_run_admission WHERE pending_task_id IS NOT NULL;

SELECT o.phase, COUNT(*) AS tasks, MIN(o.next_check_at) AS earliest_check_ms
FROM plan_run r JOIN plan_run_operation o ON o.task_id=r.task_id AND o.operation_id=r.current_operation_id
WHERE r.status IN ('SAVING','RECONCILING')
GROUP BY o.phase;

-- 这三项计数应为零。事件保留策略正式启用时需区分裁剪窗口。
SELECT COUNT(*) AS missing_current_event
FROM plan_run r LEFT JOIN plan_run_event e ON e.task_id=r.task_id AND e.seq=r.event_seq
WHERE e.seq IS NULL;

SELECT COUNT(*) AS mismatched_wait
FROM plan_run r LEFT JOIN plan_run_interaction i ON i.open_task_id=r.task_id
WHERE (r.status IN ('WAITING_CHOICE','WAITING_FINAL')) <> (i.interaction_id IS NOT NULL)
   OR NOT (i.interaction_id <=> r.interaction_id)
   OR NOT (i.expires_at <=> r.expires_at)
   OR i.base_draft_version <> r.draft_version;

SELECT COUNT(*) AS missing_current_draft
FROM plan_run r LEFT JOIN plan_run_draft d ON d.task_id=r.task_id AND d.draft_version=r.draft_version
WHERE r.draft_version>0 AND d.draft_version IS NULL;

-- 分开观察等待、保存和对账积压。数据库时钟单位为毫秒。阈值仅供隔离演练，未作为线上告警规则。
SELECT status, COUNT(*) AS tasks,
       MAX(GREATEST(0, FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)
           - COALESCE(waiting_since,updated_at))) AS oldest_ms,
       SUM(status='RECONCILING' AND updated_at < FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)-300000)
           AS review_over_five_minutes
FROM plan_run WHERE active_user_id IS NOT NULL GROUP BY status;

SELECT COUNT(*) AS expired_leases FROM plan_run
WHERE status='RUNNING' AND lease_until <= FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000);

-- 历史仍由 Java 按任务、本人、正式原版核对。以下计数只定位异常，不允许据此重写。
SELECT COUNT(*) AS history_mismatches
FROM plan_run r LEFT JOIN plan_history h ON h.task_id=r.task_id
WHERE (r.status='COMPLETED') <> (h.id IS NOT NULL)
   OR (h.id IS NOT NULL AND (NOT (h.id <=> r.plan_id) OR NOT (h.user_id <=> r.user_id)));

SELECT COUNT(*) AS blocked_events FROM plan_run_event WHERE NOT deliverable;
