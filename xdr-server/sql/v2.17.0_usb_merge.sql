-- ============================================================================
-- v2.17.0 增量脚本：USB 外设记录按设备归并 + 清理历史噪声
--
-- 背景（问题在探针与服务端各一半）：
--   1) 服务端指纹把 lastSeen 时间戳拼了进去，探针每轮采集都刷新 lastSeen，
--      于是同一块 U 盘每轮都算"新记录"。线上实测：
--        AGENT-85CE3753  11 个设备 → 2,805 行（255 倍）
--        AGENT-5D0068E6  11 个设备 →   922 行（ 84 倍）
--        AGENT-B763DD49  16 个设备 →   471 行（ 29 倍）
--      全库 4,740 行，实际只对应约 50 台设备。
--   2) 探针侧没做存储类过滤，PCI 总线上的 USB 主机控制器、根集线器、
--      复合设备全被当成"外设"上报。实测 4,168 条 class=USB 记录里
--      3,719 条（89%）是这类噪声，中文系统尤其严重
--      （"可扩展主机控制器"不含英文 "Host Controller"，原过滤完全失效）。
--
--   本脚本负责：删掉不可归并的历史噪声行、把残留的多行按 deviceId 归并。
--   代码侧已改（buildFingerprint 去时间戳 + insertCount 计数 + 探针存储类过滤），
--   升级后新数据自动归并。
--
-- 幂等：可重复执行。删除与改写只作用于旧格式指纹（含 '|' 分隔的时间戳）。
--
-- ⚠ 反斜杠陷阱（本脚本第一版就踩了）：
--   Windows 的 deviceId 里全是反斜杠（`USBSTOR\Disk&Ven_...`）。
--   在 MySQL 里写 `LIKE 'USB\\ROOT_HUB%'` 会**两层**解释反斜杠：
--   字面量先解析成 `USB\ROOT_HUB%`，LIKE 再把 `\R` 当作转义 → 实际模式是
--   `USBROOT_HUB%`，永远匹配不上。所以下面一律用 INSTR / LEFT 做纯字面量比较，
--   这两个函数不解释转义字符。只有中文名称匹配才用 LIKE（不含反斜杠，安全）。
-- ============================================================================

USE xdr_asset;

-- ---------------------------------------------------------------------------
-- 0. 执行前快照（出问题时可据此还原）
--    只备份 USB 旧格式行，避免整表 dump 占空间。
--    INSERT IGNORE：重复执行时不会因主键冲突报错，也不会写出重复快照。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS host_asset_record_usb_bak_v2170 LIKE host_asset_record;

INSERT IGNORE INTO host_asset_record_usb_bak_v2170
SELECT * FROM host_asset_record
WHERE asset_type = 'USB' AND deleted = 0 AND asset_fingerprint LIKE '%|%';

SELECT COUNT(*) AS backed_up_rows FROM host_asset_record_usb_bak_v2170;

-- ---------------------------------------------------------------------------
-- 1. 统计待清理对象（先看，不删）
-- ---------------------------------------------------------------------------
SELECT
    COUNT(*)                                                     AS total_usb,
    SUM(INSTR(dev, 'USBSTOR\\') = 1)                             AS usbstor_rows,
    SUM(INSTR(dev, 'PCI\\') = 1)                                 AS pci_rows,
    SUM(INSTR(dev, 'USB\\ROOT_HUB') = 1)                         AS root_hub_rows
FROM (
    SELECT JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')) AS dev
    FROM host_asset_record
    WHERE asset_type = 'USB' AND deleted = 0
) t;

-- ---------------------------------------------------------------------------
-- 2. 删除噪声行
--
--    2.0 已归并行（指纹=纯 deviceId）里的 USBSTOR\Other& 与 SES 附属接口。
--        为什么单独列一条：这部分行指纹已不含 '|'，下面的 2.1~2.3 都带
--        `asset_fingerprint LIKE '%|%'` 限定（为的是幂等、不误伤新数据），
--        所以它们清不到。实测本机 22 行 "Other WD SES Device" 就是这么留下的：
--        同一块 WD My Passport 在 USBSTOR 下同时注册 Disk& 与 Other& 两条，
--        Other& 是硬盘盒的 SCSI 封装服务接口，不是独立设备，留着就是重复行。
--    2.1 PCI\ 前缀：PCI 总线上的 USB 主机控制器，物理上就不是外设
--    2.2 USB\ROOT_HUB 前缀：根集线器
--    2.3 USB\VID_xxx&PID_xxx 且名称是集线器/控制器/复合设备/HID
-- ---------------------------------------------------------------------------
DELETE FROM host_asset_record
WHERE asset_type = 'USB'
  AND deleted = 0
  AND INSTR(JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')), 'USBSTOR\\Other&') = 1;

SELECT ROW_COUNT() AS deleted_usbstor_other_rows;

DELETE FROM host_asset_record
WHERE asset_type = 'USB'
  AND deleted = 0
  AND asset_fingerprint LIKE '%|%'
  AND (
        INSTR(JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')), 'PCI\\') = 1
     OR INSTR(JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')), 'USB\\ROOT_HUB') = 1
     -- USB4\ROOT_DEVICE_ROUTER：USB4 主控的根路由器，与主机控制器同性质
     OR INSTR(JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')), 'USB4\\') = 1
     -- SCSI\DISK&VEN_NVME：内置 NVMe 固态盘被旧探针当成外设上报过（本机实测有 179 行）
     OR INSTR(JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')), 'SCSI\\') = 1
     OR (
          INSTR(JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')), 'USB\\VID') = 1
          AND (
                JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%集线器%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%主机控制器%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%主机路由器%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%根路由器%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%复合设备%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%HUB%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%Hub%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%Host Controller%'
             OR JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.name')) LIKE '%Composite Device%'
          )
        )
      );

SELECT ROW_COUNT() AS deleted_noise_rows;

-- ---------------------------------------------------------------------------
-- 3. 残留旧行按 deviceId 归并
--    同 deviceId 只保留 last_updated 最大的一行，
--    首见时间取该 deviceId 的最早 first_seen，插入次数记为原行数。
-- ---------------------------------------------------------------------------
CREATE TEMPORARY TABLE tmp_usb_merge AS
SELECT
    agent_id,
    JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId')) AS dev_id,
    COUNT(*)          AS row_cnt,
    MIN(first_seen)   AS min_first_seen,
    MAX(last_updated) AS max_last_updated
FROM host_asset_record
WHERE asset_type = 'USB' AND deleted = 0 AND asset_fingerprint LIKE '%|%'
GROUP BY agent_id, JSON_UNQUOTE(JSON_EXTRACT(asset_data, '$.deviceId'));

-- 3.1 更新保留下来的那一行（last_updated 最大者）
UPDATE host_asset_record r
JOIN tmp_usb_merge m
  ON m.agent_id = r.agent_id
 AND m.dev_id   = JSON_UNQUOTE(JSON_EXTRACT(r.asset_data, '$.deviceId'))
SET
    r.first_seen   = m.min_first_seen,
    r.last_updated = m.max_last_updated,
    r.asset_data   = JSON_SET(r.asset_data, '$.insertCount', m.row_cnt)
WHERE r.asset_type = 'USB' AND r.deleted = 0
  AND r.asset_fingerprint LIKE '%|%'
  AND r.last_updated = m.max_last_updated;

-- 3.2 删掉同 deviceId 的其余旧行
DELETE r FROM host_asset_record r
JOIN tmp_usb_merge m
  ON m.agent_id = r.agent_id
 AND m.dev_id   = JSON_UNQUOTE(JSON_EXTRACT(r.asset_data, '$.deviceId'))
WHERE r.asset_type = 'USB' AND r.deleted = 0
  AND r.asset_fingerprint LIKE '%|%'
  AND r.last_updated <> m.max_last_updated;

DROP TEMPORARY TABLE IF EXISTS tmp_usb_merge;

-- 3.3 指纹改成新格式（纯 deviceId）。
--     不改的话，下一轮探针按新指纹上报会再插一行，一条设备变两行。
UPDATE host_asset_record r
SET r.asset_fingerprint = JSON_UNQUOTE(JSON_EXTRACT(r.asset_data, '$.deviceId'))
WHERE r.asset_type = 'USB' AND r.deleted = 0
  AND r.asset_fingerprint LIKE '%|%';

-- deviceId 缺失的行无法归并，指纹会被写成 'null'，直接删掉。
DELETE FROM host_asset_record
WHERE asset_type = 'USB' AND deleted = 0
  AND (asset_fingerprint IS NULL OR asset_fingerprint = 'null' OR asset_fingerprint = '');

-- ---------------------------------------------------------------------------
-- 4. 核对：归并后应满足 行数 == 设备数
-- ---------------------------------------------------------------------------
SELECT
    agent_id,
    COUNT(*)                          AS rows_after,
    COUNT(DISTINCT asset_fingerprint) AS devices_after
FROM host_asset_record
WHERE asset_type = 'USB' AND deleted = 0
GROUP BY agent_id
ORDER BY rows_after DESC;

SELECT
    COUNT(*)                                                      AS total_usb,
    SUM(asset_fingerprint LIKE '%|%')                             AS still_old_format,
    SUM(INSTR(asset_fingerprint, 'PCI\\') = 1)                    AS still_pci_noise,
    SUM(INSTR(asset_fingerprint, 'USB\\ROOT_HUB') = 1)            AS still_root_hub,
    SUM(INSTR(asset_fingerprint, 'SCSI\\') = 1)                   AS still_scsi,
    SUM(INSTR(asset_fingerprint, 'USB4\\') = 1)                   AS still_usb4
FROM host_asset_record
WHERE asset_type = 'USB' AND deleted = 0;
