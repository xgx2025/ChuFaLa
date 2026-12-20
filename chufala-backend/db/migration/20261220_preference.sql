CREATE TABLE `travel_preference` (
  `user_id` bigint NOT NULL COMMENT '授权用户编号，每人最多一行',
  `tags` varchar(64) NOT NULL COMMENT '用户主动选定的旅行兴趣标签，清除后为空串',
  `revision` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '随机版本标识，阻止旧页面覆盖新选择',
  `authorized_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最近一次主动授权时间',
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近一次保存或清除时间',
  PRIMARY KEY (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本人授权的长期旅行偏好，撤回时删除整行';
