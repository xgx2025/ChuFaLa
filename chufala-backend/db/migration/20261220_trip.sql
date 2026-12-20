-- M4.2. Existing plan_history rows are immutable first versions.
CREATE TABLE `plan_proposal` (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY COMMENT '提案编号',
  plan_id BIGINT NOT NULL COMMENT '所属行程编号',
  user_id BIGINT NOT NULL COMMENT '行程所有者编号',
  message_id BIGINT NOT NULL UNIQUE COMMENT '生成提案的助手消息编号',
  base_version INT NOT NULL COMMENT '比较时的基础版本号',
  diff JSON NOT NULL COMMENT '调整前后的时间、路程、住宿和费用',
  proposed_result JSON NOT NULL COMMENT '等待确认的行程快照',
  status VARCHAR(12) NOT NULL DEFAULT 'PENDING' COMMENT '提案状态（待确认、已拒绝、已应用或已撤销）',
  applied_version INT NULL COMMENT '确认后生成的版本号',
  undone_version INT NULL COMMENT '撤销后生成的版本号',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '提案创建时间',
  INDEX idx_proposal_plan (plan_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `plan_version` (
  plan_id BIGINT NOT NULL COMMENT '所属行程编号',
  version_no INT NOT NULL COMMENT '行程版本号，首版保存在原行程表',
  proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '来源提案编号',
  operation VARCHAR(10) NOT NULL COMMENT '版本操作（确认或撤销）',
  source_version INT NOT NULL COMMENT '提案所依据的原行程版本号',
  plan_result JSON NOT NULL COMMENT '该版本的完整行程快照',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '版本创建时间',
  PRIMARY KEY (plan_id,version_no),
  UNIQUE KEY uk_proposal_operation (proposal_id,operation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
