CREATE TABLE `plan_run_admission` (
  user_id BIGINT PRIMARY KEY COMMENT '规划用户编号',
  revision BIGINT NOT NULL DEFAULT 0 COMMENT '普通规划准入序号，防止跨事务误用旧检查结果',
  pending_task_id CHAR(36) COMMENT '已预留且尚未确认 Redis 结果的普通任务',
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '最近一次准入变更时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='跨版本规划准入守卫';

CREATE TABLE `plan_run` (
  task_id CHAR(36) PRIMARY KEY COMMENT '交互任务编号',
  user_id BIGINT NOT NULL COMMENT '登录用户编号',
  create_request_id CHAR(36) NOT NULL COMMENT '用户创建请求编号',
  request_digest CHAR(64) NOT NULL COMMENT '原始表单及偏好版本的规范摘要',
  workflow_version VARCHAR(32) NOT NULL COMMENT '工作流版本',
  schema_version INT NOT NULL COMMENT '协议版本',
  graph_revision VARCHAR(64) NOT NULL COMMENT '不可变图修订号',
  destination VARCHAR(100) NOT NULL COMMENT '行程目的地',
  departure_end BIGINT NOT NULL COMMENT '出发日结束时刻，毫秒时间戳',
  plan_json JSON NOT NULL COMMENT '应用本次偏好后的规划输入',
  status VARCHAR(24) NOT NULL COMMENT '任务业务状态',
  active_user_id BIGINT GENERATED ALWAYS AS (IF(status IN ('COMPLETED','FAILED','CANCELLED','EXPIRED'),NULL,user_id)) STORED COMMENT '未结束时独占用户，终态自动释放',
  step VARCHAR(32) NOT NULL COMMENT '当前执行步骤',
  epoch INT NOT NULL DEFAULT 0 COMMENT '执行权代次',
  worker_id VARCHAR(128) COMMENT '当前执行实例',
  python_binding VARCHAR(256) COMMENT '本批次进程及启动标识',
  lease_until BIGINT COMMENT '租约截止毫秒时间戳',
  current_operation_id CHAR(36) NOT NULL COMMENT '当前逻辑操作编号',
  draft_version INT NOT NULL DEFAULT 0 COMMENT '当前草稿版本',
  interaction_id CHAR(36) COMMENT '唯一开放的交互编号',
  revision_count INT NOT NULL DEFAULT 0 COMMENT '用户实际修订次数',
  refresh_count INT NOT NULL DEFAULT 0 COMMENT '重新核价次数',
  graph_generation INT NOT NULL DEFAULT 1 COMMENT '图代次',
  thread_id CHAR(36) NOT NULL COMMENT '本代图线程编号',
  checkpoint_id VARCHAR(128) COMMENT '最近接受的图检查点',
  snapshot_digest CHAR(64) COMMENT '本次运算引用的可信快照摘要',
  event_seq BIGINT NOT NULL DEFAULT 0 COMMENT '已提交事件高水位',
  public_json JSON NOT NULL COMMENT '该水位的本人公开快照',
  active_ms BIGINT NOT NULL DEFAULT 0 COMMENT '已结算活动时长毫秒',
  active_since BIGINT COMMENT '本轮活动起始毫秒时间戳',
  deadline BIGINT COMMENT '当前运行期限毫秒时间戳',
  waited_ms BIGINT NOT NULL DEFAULT 0 COMMENT '累计已结算等待毫秒数',
  waiting_since BIGINT COMMENT '本轮等待起始毫秒时间戳',
  expires_at BIGINT COMMENT '本轮等待截止毫秒时间戳',
  frozen_digest CHAR(64) COMMENT '封存结果的服务端摘要',
  plan_id BIGINT COMMENT '确认保存后的正式历史编号',
  created_at BIGINT NOT NULL COMMENT '创建毫秒时间戳',
  updated_at BIGINT NOT NULL COMMENT '最后业务变更毫秒时间戳',
  UNIQUE KEY uq_run_create (user_id,create_request_id),
  UNIQUE KEY uq_run_active (active_user_id),
  UNIQUE KEY uq_run_thread (thread_id),
  KEY ix_run_list (user_id,updated_at,task_id),
  KEY ix_run_status (user_id,status,updated_at),
  KEY ix_run_lease (status,lease_until,task_id),
  KEY ix_run_queue (status,updated_at,task_id),
  KEY ix_run_expiry (status,expires_at,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='交互规划任务';

CREATE TABLE `plan_run_snapshot` (
  task_id CHAR(36) NOT NULL COMMENT '所属任务编号',
  digest CHAR(64) NOT NULL COMMENT '候选及已核验状态的规范摘要',
  payload JSON NOT NULL COMMENT '节点输入或归档的预算输入，按任务去重',
  PRIMARY KEY (task_id,digest)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='只追加的规划输入快照';

CREATE TABLE `plan_run_draft` (
  task_id CHAR(36) NOT NULL COMMENT '所属任务编号',
  draft_version INT NOT NULL COMMENT '只追加的草稿版本',
  parent_version INT NOT NULL COMMENT '来源草稿，零表示初稿',
  source_operation_id CHAR(36) NOT NULL COMMENT '产生草稿的唯一操作',
  source_kind VARCHAR(16) NOT NULL COMMENT '初稿、用户修订或重新核价',
  snapshot_digest CHAR(64) NOT NULL COMMENT '已核候选和行程快照引用',
  content_digest CHAR(64) NOT NULL COMMENT '图返回的草稿内容摘要',
  draft_json JSON NOT NULL COMMENT '草稿版本、修订次数、差异和含缺项的费用',
  created_at BIGINT NOT NULL COMMENT '入账毫秒时间戳',
  PRIMARY KEY (task_id,draft_version),
  UNIQUE KEY uq_draft_source (task_id,source_operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='不可变交互草稿';

CREATE TABLE `plan_run_interaction` (
  interaction_id CHAR(36) PRIMARY KEY COMMENT '服务端交互编号',
  task_id CHAR(36) NOT NULL COMMENT '所属任务编号',
  base_draft_version INT NOT NULL COMMENT '展示的草稿版本',
  reason VARCHAR(32) NOT NULL COMMENT '等待原因',
  options_json JSON NOT NULL COMMENT '签发选项和内部预览摘要的映射',
  interrupt_id VARCHAR(128) NOT NULL COMMENT '当前图中断引用',
  expires_at BIGINT NOT NULL COMMENT '选择截止毫秒时间戳',
  status VARCHAR(16) NOT NULL COMMENT '开放、已消费、失效、过期或取消',
  consumed_operation_id CHAR(36) COMMENT '占用此轮的决定操作编号',
  open_task_id CHAR(36) GENERATED ALWAYS AS (IF(status='OPEN',task_id,NULL)) STORED COMMENT '每项任务最多一个开放交互',
  UNIQUE KEY uq_interaction_open (open_task_id),
  KEY ix_interaction_draft (task_id,base_draft_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='用户选择及中断映射';

CREATE TABLE `plan_run_operation` (
  operation_id CHAR(36) PRIMARY KEY COMMENT '稳定逻辑操作编号',
  task_id CHAR(36) NOT NULL COMMENT '所属任务编号',
  request_id CHAR(36) COMMENT '用户请求编号，系统操作为空',
  logical_key VARCHAR(160) NOT NULL COMMENT '操作去重键，不含执行代次',
  action VARCHAR(32) NOT NULL COMMENT '创建、节点、预算、选择、刷新或取消',
  request_digest CHAR(64) COMMENT '客户端规范请求摘要',
  input_digest CHAR(64) NOT NULL COMMENT '逻辑输入摘要',
  parent_json JSON COMMENT '预期图代、线程、父检查点及基版',
  input_json JSON COMMENT '步骤或交互映射和快照引用',
  checked_json JSON COMMENT '发出选择前已核对的交互、预览和采样凭据',
  review_attempts INT NOT NULL DEFAULT 0 COMMENT '核价暂不可用后的复查次数',
  phase VARCHAR(24) NOT NULL COMMENT '操作处理阶段',
  receipt_json JSON COMMENT '不可变的受理回执',
  result_digest CHAR(64) COMMENT '已入账结果摘要',
  result_json JSON COMMENT '经复核的节点增量、用量或图回执',
  retries INT NOT NULL DEFAULT 0 COMMENT '已接管次数',
  next_check_at BIGINT COMMENT '待对账复查毫秒时间戳',
  UNIQUE KEY uq_operation_request (task_id,request_id),
  UNIQUE KEY uq_operation_logic (task_id,logical_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='规划操作回执及去重凭据';

CREATE TABLE `plan_run_event` (
  task_id CHAR(36) NOT NULL COMMENT '所属任务编号',
  seq BIGINT NOT NULL COMMENT '单任务递增事件号',
  operation_id CHAR(36) NOT NULL COMMENT '关联操作编号',
  event_kind VARCHAR(32) NOT NULL COMMENT '公开事件类型',
  ordinal INT NOT NULL COMMENT '该操作内同类事件序号',
  payload JSON NOT NULL COMMENT '公开快照事件，不含内部执行信息',
  created_at BIGINT NOT NULL COMMENT '写入毫秒时间戳',
  deliverable BOOLEAN NOT NULL DEFAULT TRUE COMMENT '允许本人重放',
  PRIMARY KEY (task_id,seq),
  UNIQUE KEY uq_event_operation (task_id,operation_id,event_kind,ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='与规划状态同事务提交的有序事件';
