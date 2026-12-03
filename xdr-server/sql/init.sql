-- =============================================
-- XDR平台数据库初始化脚本
-- =============================================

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
    INDEX idx_agent_time (agent_id, first_seen, last_updated)
);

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
    deleted INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE INDEX idx_agent_type (agent_id, type),
    INDEX idx_status (status)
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
