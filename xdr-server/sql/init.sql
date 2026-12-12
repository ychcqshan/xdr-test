-- =============================================
-- XDR平台数据库初始化脚本
-- =============================================

-- 必须显式声明连接字符集：库表虽然是 utf8mb4，但客户端默认可能是 latin1，
-- 用 `mysql -e "source init.sql"` 执行时中文会被双重编码（存进库变成 ç³»ç»Ÿ…）。
SET NAMES utf8mb4;

-- 认证服务数据库
CREATE DATABASE IF NOT EXISTS xdr_auth DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_auth;

CREATE TABLE IF NOT EXISTS user_info (
    id VARCHAR(36) PRIMARY KEY,
    login_name VARCHAR(50) NOT NULL UNIQUE,
    password VARCHAR(255) NOT NULL,
    real_name VARCHAR(50) NOT NULL,
    role VARCHAR(20) NOT NULL DEFAULT 'OPERATOR' COMMENT 'ADMIN/AUDITOR/OPERATOR',
    unit_level1 VARCHAR(100) COMMENT '一级单位/集团',
    unit_level2 VARCHAR(100) COMMENT '二级单位',
    unit_level3 VARCHAR(100) COMMENT '三级单位',
    unit_level4 VARCHAR(100) COMMENT '四级单位',
    department VARCHAR(100) COMMENT '部门',
    post VARCHAR(50) COMMENT '岗位',
    phone VARCHAR(20),
    email VARCHAR(100),
    status INT NOT NULL DEFAULT 1 COMMENT '0-禁用 1-正常',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

-- 默认管理员 (密码: admin123)
INSERT IGNORE INTO user_info (id, login_name, password, real_name, role, status, deleted)
VALUES (UUID(), 'admin', '$2a$10$OMGO5pKK2Jz7Go5hGCPbvO2N7WaBy8Cd1jeP7ovSULuj0Af/2/.Ka', '系统管理员', 'ADMIN', 1, 0);

-- =============================================
-- 资产服务数据库
CREATE DATABASE IF NOT EXISTS xdr_asset DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_asset;

CREATE TABLE IF NOT EXISTS asset (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL UNIQUE COMMENT 'Agent唯一标识',
    hostname VARCHAR(100),
    os_type VARCHAR(20) COMMENT 'WINDOWS/KYLIN/UOS/EULER',
    os_version VARCHAR(50),
    cpu_arch VARCHAR(20) COMMENT 'x86_64/ARM64/LoongArch',
    cpu_model VARCHAR(100),
    memory_total BIGINT COMMENT '内存总量(字节)',
    disk_total BIGINT COMMENT '磁盘总量(字节)',
    mac_address VARCHAR(50),
    ip_address VARCHAR(50),
    agent_version VARCHAR(20),
    status VARCHAR(20) NOT NULL DEFAULT 'OFFLINE' COMMENT 'ONLINE/OFFLINE/UPGRADING',
    group_id VARCHAR(36),
    unit_level1 VARCHAR(100),
    unit_level2 VARCHAR(100),
    department VARCHAR(100),
    responsible_person VARCHAR(50) COMMENT '资产责任人(由AssetUser映射)',
    risk_score INT DEFAULT 100 COMMENT '0-100风险评分',
    last_heartbeat DATETIME,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_status (status),
    INDEX idx_group_id (group_id)
);

CREATE TABLE IF NOT EXISTS asset_group (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    parent_id VARCHAR(36) COMMENT '父分组ID，NULL表示顶级',
    description VARCHAR(255),
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS asset_user (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL UNIQUE,
    username VARCHAR(50) NOT NULL COMMENT '终端使用人',
    unit_level1 VARCHAR(100) COMMENT '一级单位/集团',
    unit_level2 VARCHAR(100) COMMENT '二级单位',
    unit_level3 VARCHAR(100) COMMENT '三级单位',
    unit_level4 VARCHAR(100) COMMENT '四级单位',
    department VARCHAR(100) COMMENT '部门',
    post VARCHAR(50) COMMENT '岗位',
    phone VARCHAR(20),
    email VARCHAR(100),
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id)
);

CREATE TABLE IF NOT EXISTS host_asset_record (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    asset_type VARCHAR(20) NOT NULL COMMENT 'PROCESS/NETWORK/SOFTWARE/USB/LOGIN',
    asset_fingerprint VARCHAR(255) NOT NULL COMMENT '资产指纹Hash',
    asset_data JSON NOT NULL COMMENT '详细快照数据',
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/INACTIVE',
    first_seen DATETIME NOT NULL,
    last_updated DATETIME NOT NULL,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE INDEX idx_agent_fp (agent_id, asset_type, asset_fingerprint),
    INDEX idx_status_time (status, last_updated),
    INDEX idx_agent_time (agent_id, first_seen, last_updated),
    -- 覆盖索引：单机按类型计数（智能问答 /assets/{id}/summary）可走索引扫描，不回表
    INDEX idx_agent_status_type (agent_id, status, deleted, asset_type),
    -- 最近 N 条事件（流量/DNS 审计、最近登录）：按 (agent,type,时间) 直接倒序取，避免 filesort
    INDEX idx_agent_type_time (agent_id, asset_type, last_updated)
);

-- 存量库升级：单机按类型计数原走 idx_agent_fp，需回表过滤 status/deleted 再分组。
-- 单台终端快照可达十余万条时该查询 2.5s，补覆盖索引后 0.1s。可重复执行。
SET @idx_exists := (SELECT COUNT(*) FROM information_schema.statistics
                    WHERE table_schema = DATABASE() AND table_name = 'host_asset_record'
                      AND index_name = 'idx_agent_status_type');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE host_asset_record ADD INDEX idx_agent_status_type (agent_id, status, deleted, asset_type)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 存量库升级：流量/DNS 审计按 (agent_id, asset_type, last_updated DESC) 取最近 N 条。
-- 缺这个索引时 MySQL 走 idx_agent_fp 再 filesort 十万行（实测 2.7s），补上后 20ms 量级。可重复执行。
SET @idx_exists := (SELECT COUNT(*) FROM information_schema.statistics
                    WHERE table_schema = DATABASE() AND table_name = 'host_asset_record'
                      AND index_name = 'idx_agent_type_time');
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE host_asset_record ADD INDEX idx_agent_type_time (agent_id, asset_type, last_updated)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- =============================================
-- 基线服务数据库
CREATE DATABASE IF NOT EXISTS xdr_baseline DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_baseline;

CREATE TABLE IF NOT EXISTS baseline (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    type VARCHAR(20) NOT NULL COMMENT 'PROCESS/PORT/USB/LOGIN/SOFTWARE',
    status VARCHAR(20) NOT NULL DEFAULT 'LEARNING' COMMENT 'LEARNING/PENDING_REVIEW/ACTIVE/INACTIVE',
    version INT NOT NULL DEFAULT 1,
    learning_start DATETIME,
    learning_end DATETIME,
    learning_duration_hours INT COMMENT '学习时长(小时)',
    unit_level1 VARCHAR(100),
    unit_level2 VARCHAR(100),
    unit_level3 VARCHAR(100),
    unit_level4 VARCHAR(100),
    responsible_person VARCHAR(50),
    sample_rounds INT NOT NULL DEFAULT 0 COMMENT '学习期已收到的快照轮次',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE INDEX idx_agent_type (agent_id, type),
    INDEX idx_status (status)
);

-- 存量库升级：学习改为"边收边学"后需要记录采样轮次。可重复执行。
SET @col_exists := (SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = DATABASE() AND table_name = 'baseline'
                      AND column_name = 'sample_rounds');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE baseline ADD COLUMN sample_rounds INT NOT NULL DEFAULT 0 COMMENT ''学习期已收到的快照轮次'' AFTER responsible_person',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 学习采样：学习期内 Agent 每上报一轮快照，就把其中每一项累加一次。
-- 学习结束时按 seen_count / sample_rounds 决定哪些项进基线，
-- 这样常驻进程（每轮都在）会被保留，偶发进程（只出现一两轮）会被过滤。
-- 不能用 host_asset_record 的历史反推：那是每个指纹一条的幂等表，
-- last_updated 只是"最后一次出现时间"，按它分组得到的"快照"每轮只有几条，频率恒低于阈值。
CREATE TABLE IF NOT EXISTS baseline_sample (
    id VARCHAR(36) PRIMARY KEY,
    baseline_id VARCHAR(36) NOT NULL,
    item_key VARCHAR(512) NOT NULL COMMENT '比对键值（原文）',
    item_hash CHAR(32) NOT NULL COMMENT 'item_key 的 md5，用作唯一键，避免长路径超索引长度',
    item_data TEXT COMMENT '该项最近一次上报的原始数据',
    seen_count INT NOT NULL DEFAULT 0 COMMENT '在多少轮快照中出现过',
    first_seen DATETIME,
    last_seen DATETIME,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE INDEX uk_sample_key (baseline_id, item_hash),
    INDEX idx_sample_baseline (baseline_id)
);

CREATE TABLE IF NOT EXISTS baseline_item (
    id VARCHAR(36) PRIMARY KEY,
    baseline_id VARCHAR(36) NOT NULL,
    item_key VARCHAR(255) NOT NULL COMMENT '比对键值',
    item_data JSON NOT NULL COMMENT '基线项完整数据',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_baseline_id (baseline_id)
);

-- 基线比对记录：Agent 每次快照比对落一条，供偏差趋势与统计使用
CREATE TABLE IF NOT EXISTS baseline_diff (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    baseline_id VARCHAR(36) COMMENT '本次比对所用的基线版本',
    type VARCHAR(20) NOT NULL COMMENT 'PROCESS/PORT/USB/LOGIN/SOFTWARE',
    added_count INT NOT NULL DEFAULT 0,
    removed_count INT NOT NULL DEFAULT 0,
    modified_count INT NOT NULL DEFAULT 0,
    total_diff INT NOT NULL DEFAULT 0,
    detail JSON COMMENT '差异明细 added/removed/modified',
    collected_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_type_time (agent_id, type, collected_at),
    INDEX idx_collected_at (collected_at)
);

-- =============================================
-- 威胁服务数据库
CREATE DATABASE IF NOT EXISTS xdr_threat DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_threat;

CREATE TABLE IF NOT EXISTS alert (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    level VARCHAR(20) NOT NULL COMMENT 'CRITICAL/HIGH/MEDIUM/LOW',
    status VARCHAR(20) NOT NULL DEFAULT 'NEW' COMMENT 'NEW/ACKNOWLEDGED/RESOLVED/IGNORED',
    threat_type VARCHAR(50) COMMENT 'RANSOMWARE/LATERAL_MOVEMENT/FILELESS/BASELINE_VIOLATION',
    title VARCHAR(200),
    description TEXT,
    raw_event JSON COMMENT '原始事件数据',
    attack_chain_id VARCHAR(36),
    priority INT DEFAULT 0 COMMENT '优先级',
    resolved_at DATETIME,
    resolved_by VARCHAR(50),
    resolve_comment TEXT,
    response_status VARCHAR(20) COMMENT 'PENDING / EXECUTED / FAILED / CANCELED',
    response_action VARCHAR(50) COMMENT 'ISOLATE / TERMINATE_PROCESS / DELETE_FILE',
    unit_level1 VARCHAR(100),
    unit_level2 VARCHAR(100),
    unit_level3 VARCHAR(100),
    unit_level4 VARCHAR(100),
    responsible_person VARCHAR(50),
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_level (level),
    INDEX idx_status (status),
    INDEX idx_created_at (created_at)
);

CREATE TABLE IF NOT EXISTS event (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    event_type VARCHAR(50) NOT NULL COMMENT 'PROCESS/NETWORK/USB/LOGIN/ASSET/BASELINE_DIFF',
    event_data JSON NOT NULL,
    priority VARCHAR(20) DEFAULT 'LOW' COMMENT 'CRITICAL/HIGH/LOW',
    processed INT DEFAULT 0 COMMENT '0-未处理 1-已处理',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_event_type (event_type),
    INDEX idx_created_at (created_at)
);

CREATE TABLE IF NOT EXISTS host_asset (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    asset_type VARCHAR(20) NOT NULL COMMENT 'PROCESS, NETWORK',
    asset_id VARCHAR(255) NOT NULL COMMENT 'Unique key (e.g., pid|name|createTime)',
    asset_data JSON NOT NULL COMMENT 'Full JSON details',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_asset_type (asset_type),
    UNIQUE INDEX idx_agent_asset (agent_id, asset_type, asset_id)
);

-- =============================================
-- 策略服务数据库
CREATE DATABASE IF NOT EXISTS xdr_policy DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_policy;

CREATE TABLE IF NOT EXISTS policy (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    scope VARCHAR(20) NOT NULL COMMENT 'GLOBAL, GROUP, AGENT',
    target_id VARCHAR(36) COMMENT 'groupId or agentId',
    content TEXT NOT NULL COMMENT 'JSON string of policy details',
    version INT NOT NULL DEFAULT 1,
    status INT NOT NULL DEFAULT 1 COMMENT '0-INACTIVE 1-ACTIVE',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS response_command (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    command_type VARCHAR(50) NOT NULL COMMENT 'KILL_PROCESS, DELETE_FILE, ISOLATE',
    command_data TEXT COMMENT 'JSON string',
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING, SENT, EXECUTED, FAILED',
    error_message TEXT,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_status (status)
);

-- =============================================
-- 升级服务数据库
CREATE DATABASE IF NOT EXISTS xdr_upgrade DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_upgrade;

CREATE TABLE IF NOT EXISTS upgrade_package (
    id VARCHAR(36) PRIMARY KEY,
    version VARCHAR(20) NOT NULL,
    platform VARCHAR(20) NOT NULL COMMENT 'windows, linux, darwin',
    arch VARCHAR(20) NOT NULL COMMENT 'x86_64, arm64',
    file_name VARCHAR(255) NOT NULL,
    checksum VARCHAR(64) NOT NULL COMMENT 'SHA-256',
    file_size BIGINT NOT NULL,
    release_notes TEXT,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS upgrade_task (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    package_id VARCHAR(36) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING, DOWNLOADING, INSTALLING, SUCCESS, FAILED',
    error_message TEXT,
    progress INT DEFAULT 0 COMMENT '0-100',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_status (status)
);

-- =============================================
-- 合规服务数据库
CREATE DATABASE IF NOT EXISTS xdr_compliance DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_compliance;

CREATE TABLE IF NOT EXISTS compliance_standard (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    description TEXT,
    version VARCHAR(20),
    content TEXT NOT NULL COMMENT 'JSON definition of check items',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS compliance_result (
    id VARCHAR(36) PRIMARY KEY,
    agent_id VARCHAR(50) NOT NULL,
    standard_id VARCHAR(36) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PASS' COMMENT 'PASS, FAIL, WARNING',
    details TEXT COMMENT 'JSON results of individual check items',
    score INT DEFAULT 0,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_agent_id (agent_id),
    INDEX idx_status (status)
);

-- =============================================
-- 智能分析服务数据库（insight-service 8008）
-- 只存会话与消息，不复制业务数据：依据一律按引用 id 回查现场，
-- 避免"分析结论用的数据和资产页看到的数据不是同一份"。
-- =============================================
CREATE DATABASE IF NOT EXISTS xdr_insight DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE xdr_insight;

-- 会话：绑定实体 + 当前角色。user_id 来自网关透传的 X-User-Id，会话仅本人可见。
CREATE TABLE IF NOT EXISTS chat_session (
    id VARCHAR(36) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL COMMENT '归属用户（网关 X-User-Id）',
    title VARCHAR(200) NOT NULL,
    agent_role VARCHAR(32) NOT NULL DEFAULT 'threat' COMMENT 'overview/threat/response/compliance',
    bound_type VARCHAR(32) COMMENT 'AGENT/ALERT/BASELINE/MODULE/空',
    bound_id VARCHAR(64),
    bound_label VARCHAR(200),
    message_count INT NOT NULL DEFAULT 0,
    last_active_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_user_active (user_id, last_active_at)
);

-- 消息：content 是结论一句话，answer 是正文，payload 是 evidence/actions/steps 的 JSON。
-- 拆成三列而不是整段 JSON，是为了列表页与"结论摘要"能直接走索引，不必解析大字段。
CREATE TABLE IF NOT EXISTS chat_message (
    id VARCHAR(36) PRIMARY KEY,
    session_id VARCHAR(36) NOT NULL,
    role VARCHAR(16) NOT NULL COMMENT 'user/assistant',
    agent_role VARCHAR(32) COMMENT '回答角色，user 消息为空',
    content TEXT COMMENT '结论（一句话）',
    answer LONGTEXT COMMENT '正文段落',
    payload LONGTEXT COMMENT 'JSON: evidence[], actions[], steps[], confidence, mode, followUps',
    intent VARCHAR(32),
    mode VARCHAR(16) NOT NULL DEFAULT 'rule' COMMENT 'rule/hybrid',
    duration_ms INT DEFAULT 0,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '毫秒精度：同一轮问答的两条消息必须能分出先后',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX idx_session_time (session_id, created_at)
);

-- 存量库升级：DATETIME 只有秒精度，同一轮的用户消息与回答会落到同一秒，
-- 列表按时间排序时会出现"回答排在自己问题前面"。这里补成毫秒精度，可重复执行。
ALTER TABLE chat_message MODIFY created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3);
ALTER TABLE chat_message MODIFY updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3);

-- Skill 启停（按用户维度，不影响其他人）
CREATE TABLE IF NOT EXISTS insight_skill_pref (
    id VARCHAR(36) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    skill_id VARCHAR(64) NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_user (user_id)
);

-- 大模型配置（单行，固定 id='llm-main'）：页面改完立即生效，不需要重启服务。
-- 只影响「措辞层」：意图识别、取数、结论、依据、动作仍然由确定性代码产出，
-- 所以模型挂掉时只是回答变朴素，不会变成编数字。
-- api_key 只在服务端使用：读取接口一律返回掩码，前端永远拿不到明文。
CREATE TABLE IF NOT EXISTS llm_config (
    id VARCHAR(36) PRIMARY KEY,
    enabled TINYINT NOT NULL DEFAULT 0 COMMENT '1=启用模型改写',
    base_url VARCHAR(500) COMMENT 'OpenAI 兼容地址，可填根地址或完整 /chat/completions',
    api_key VARCHAR(500) COMMENT '仅服务端使用，接口返回掩码',
    model VARCHAR(120) COMMENT '模型名，如 deepseek-chat / qwen-plus',
    scope VARCHAR(24) NOT NULL DEFAULT 'wording' COMMENT 'wording=只润色；analysis=只追加研判；full=润色+研判',
    temperature DECIMAL(3,2) NOT NULL DEFAULT 0.30,
    max_tokens INT NOT NULL DEFAULT 900,
    timeout_ms INT NOT NULL DEFAULT 15000 COMMENT '单次调用超时，超过即回退规则模式',
    updated_by VARCHAR(64) COMMENT '最后一次修改人（网关 X-Username）',
    last_test_at DATETIME(3) COMMENT '最近一次连通测试时间',
    last_test_ok TINYINT COMMENT '1=通过 0=失败',
    last_test_msg VARCHAR(500) COMMENT '测试结果摘要（不含密钥）',
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

-- =============================================
-- 内置种子数据（幂等，可重复执行）
-- 没有这些数据，合规页与策略页打开是空白，用户无法判断是"没数据"还是"坏了"
-- =============================================

USE xdr_compliance;

INSERT IGNORE INTO compliance_standard (id, name, description, version, content) VALUES
('std-mlps-l3-terminal', '等保 2.0 三级 - 终端安全', '面向办公终端的身份鉴别、访问控制与恶意代码防范检查项', '1.0',
'[{"key":"PASSWORD_COMPLEXITY","name":"口令复杂度策略","severity":"HIGH","desc":"启用密码复杂性要求，最小长度不小于 8 位"},{"key":"LOCKOUT_THRESHOLD","name":"登录失败锁定","severity":"HIGH","desc":"连续登录失败 5 次锁定账户"},{"key":"AUDIT_PROCESS","name":"审核进程创建","severity":"MEDIUM","desc":"开启进程创建审核策略（事件 4688）"},{"key":"AUTORUN_REVIEW","name":"自启动项可控","severity":"MEDIUM","desc":"注册表 Run/Winlogon/IFEO 无异常自启动项"},{"key":"ANTIVIRUS","name":"恶意代码防范","severity":"HIGH","desc":"安装并启用防病毒产品"},{"key":"PATCH_LEVEL","name":"补丁与版本更新","severity":"LOW","desc":"操作系统版本仍在厂商支持范围内"}]');

USE xdr_policy;

INSERT IGNORE INTO policy (id, name, scope, target_id, content, version, status) VALUES
('policy-global-default', '终端安全默认策略', 'GLOBAL', NULL,
'{"ransomware":{"enabled":true,"threshold":15,"actions":["ALERT"]},"usb":{"enabled":false,"mode":"READ_ONLY","scope":["DISK_DRIVE","CD_ROM"]},"commands":{"minLevel":"HIGH","rules":[{"name":"Mimikatz 执行","pattern":"mimikatz|sekurlsa","severity":"CRITICAL","action":"BLOCK"},{"name":"编码 PowerShell","pattern":"powershell.*-enc","severity":"HIGH","action":"ALERT"}]},"alert":{"minLevel":"MEDIUM"}}',
1, 1);

-- =============================================
-- 应用账号授权（2026-12-06 补）
-- 背景：容器镜像 entrypoint 默认创建 'root'@'%'（MYSQL_ROOT_HOST 未指定时即为 %），
-- 但该账号可能历史上被单独授权过某个库；DROP DATABASE 不会清除 mysql.db 中的授权行，
-- 于是会出现「xdr_asset 能写、xdr_threat 报 1142 INSERT command denied」的诡异现象。
-- 这里对 7 个业务库统一补齐，避免新环境或恢复环境踩同一个坑。
-- 前提：'root'@'%' 已存在（mysql:8.0 官方镜像默认创建）。
-- 若报 1410 说明该环境没有这个账号，先手工创建再重跑本段：
--   CREATE USER 'root'@'%' IDENTIFIED BY '<与 MYSQL_ROOT_PASSWORD 一致>';
-- 注意：docker-entrypoint-initdb.d 只在数据目录为空时执行，已上线的库需手工执行本段。
-- =============================================

GRANT ALL PRIVILEGES ON xdr_auth.*       TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_asset.*      TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_baseline.*   TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_threat.*     TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_policy.*     TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_upgrade.*    TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_compliance.* TO 'root'@'%';
GRANT ALL PRIVILEGES ON xdr_insight.*    TO 'root'@'%';

FLUSH PRIVILEGES;
