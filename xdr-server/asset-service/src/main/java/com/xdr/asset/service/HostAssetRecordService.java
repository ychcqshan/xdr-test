package com.xdr.asset.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.asset.dto.SyncAssetRequest;
import com.xdr.asset.mapper.HostAssetRecordMapper;
import com.xdr.asset.model.HostAssetRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class HostAssetRecordService {

    /**
     * 追加型事件：只落历史、不参与"当前快照/失活"语义。
     * 这类数据量最大（TRAFFIC 每分钟几百条），必须走批量写，否则整条上报链路会被拖垮。
     */
    private static final Set<String> APPEND_ONLY_TYPES = Set.of("TRAFFIC", "DNS");

    /** 单次上报的条数上限：探针一次采集可能有上千条会话，超出部分对审计没有增量价值 */
    private static final int TRAFFIC_MAX_ITEMS = 300;
    private static final int DNS_MAX_ITEMS = 200;

    private static final int BATCH_SIZE = 200;

    @org.springframework.beans.factory.annotation.Value("${xdr.asset.event-retention-days:7}")
    private int eventRetentionDays;

    private final HostAssetRecordMapper hostAssetRecordMapper;
    private final ObjectMapper objectMapper;

    private boolean isEventAsset(String type) {
        return "USB".equals(type) || "LOGIN".equals(type) || "TRAFFIC".equals(type) || "INTRUSION_REPORT".equals(type) || "DNS".equals(type);
    }

    @Transactional(rollbackFor = Exception.class)
    public void syncAssets(SyncAssetRequest request) {
        String agentId = request.getAgentId();
        String type = request.getAssetType();
        String reportType = request.getReportType(); // FULL or INCREMENTAL
        List<Map<String, Object>> items = request.getItems();

        if (items == null || items.isEmpty()) {
            // Even if empty, a FULL report might mean current state is empty
            if ("FULL".equals(reportType) && !isEventAsset(type)) {
                hostAssetRecordMapper.markInactiveBefore(agentId, type, LocalDateTime.now());
            }
            return;
        }

        LocalDateTime syncTime = LocalDateTime.now();

        // 追加型事件走批量路径：TRAFFIC/DNS 没有"失活"概念，也不做指纹回查
        if (APPEND_ONLY_TYPES.contains(type)) {
            appendEvents(agentId, type, items, syncTime);
            return;
        }

        if ("FULL".equals(reportType)) {
            log.info("Processing FULL asset sync for agent: {}, type: {}, count: {}", agentId, type, items.size());
            // 1. Process all items as current active state
            for (Map<String, Object> item : items) {
                upsertAsset(agentId, type, item, syncTime);
            }
            // 2. Batch mark others of the SAME TYPE as INACTIVE that weren't updated
            // Skip deactivation for event-like assets (USB, LOGIN, TRAFFIC)
            if (!isEventAsset(type)) {
                hostAssetRecordMapper.markInactiveBefore(agentId, type, syncTime.minusSeconds(1));
            }
        } else {
            // INCREMENTAL
            for (Map<String, Object> item : items) {
                String action = (String) item.getOrDefault("action", "ADD");
                switch (action) {
                    case "REMOVE" -> {
                        // For event assets, we might want to keep the record but maybe tag it?
                        // For now, let's keep the standard REMOVE -> INACTIVE but ONLY for inventory
                        // assets.
                        // Event assets (USB, LOGIN) usually don't send REMOVE for historical records.
                        if (!isEventAsset(type)) {
                            removeAsset(agentId, type, item, syncTime);
                        }
                    }
                    case "UPDATE", "ADD" -> upsertAsset(agentId, type, item, syncTime);
                    default -> upsertAsset(agentId, type, item, syncTime);
                }
            }
        }
    }

    /**
     * 追加型事件批量落库（TRAFFIC / DNS）。
     *
     * 设计要点：
     *   1) 不走 upsertAsset —— 那两个类型没有"当前状态"，指纹里带 timestamp，回查永远查不到，
     *      等于每条都白跑一次 select；
     *   2) 单次上报按条数封顶，超出部分对审计无增量价值，只会把探针的 15s 预算吃光；
     *   3) 分批 INSERT IGNORE，重传幂等。
     */
    private void appendEvents(String agentId, String type, List<Map<String, Object>> items, LocalDateTime syncTime) {
        int max = "TRAFFIC".equals(type) ? TRAFFIC_MAX_ITEMS : DNS_MAX_ITEMS;
        List<Map<String, Object>> effective = items;
        if (items.size() > max) {
            if ("TRAFFIC".equals(type)) {
                // 会话按计数降序：保留流量最大的会话，单次采样的长尾噪声丢掉
                List<Map<String, Object>> sorted = new ArrayList<>(items);
                sorted.sort((a, b) -> Long.compare(asLong(b.get("count")), asLong(a.get("count"))));
                effective = sorted.subList(0, max);
            } else {
                // DNS 保留最新的 max 条（采集顺序即时间顺序）
                effective = items.subList(items.size() - max, items.size());
            }
        }

        // 同一次上报里指纹重复（探针补传/重试）先在本进程内去重，少写一条是一条
        Map<String, HostAssetRecord> dedup = new LinkedHashMap<>();
        for (Map<String, Object> item : effective) {
            if (item == null) continue;
            String fingerprint = buildFingerprint(type, item);
            if (dedup.containsKey(fingerprint)) continue;

            HostAssetRecord record = new HostAssetRecord();
            record.setId(UUID.randomUUID().toString());
            record.setAgentId(agentId);
            record.setAssetType(type);
            record.setAssetFingerprint(fingerprint);
            record.setStatus("ACTIVE");
            record.setFirstSeen(syncTime);
            record.setLastUpdated(syncTime);
            try {
                record.setAssetData(objectMapper.writeValueAsString(item));
            } catch (Exception e) {
                log.warn("事件序列化失败，跳过一条 {}: {}", type, e.getMessage());
                continue;
            }
            dedup.put(fingerprint, record);
        }

        List<HostAssetRecord> rows = new ArrayList<>(dedup.values());
        int inserted = 0;
        long begin = System.currentTimeMillis();
        for (int i = 0; i < rows.size(); i += BATCH_SIZE) {
            List<HostAssetRecord> chunk = rows.subList(i, Math.min(i + BATCH_SIZE, rows.size()));
            inserted += hostAssetRecordMapper.batchInsertIgnore(chunk);
        }
        log.info("事件批量入库 agent={} type={} 收到={} 去重后={} 新写入={} 耗时={}ms",
                agentId, type, items.size(), rows.size(), inserted, System.currentTimeMillis() - begin);
    }

    private long asLong(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    /**
     * 追加型事件的保留期清理。
     * 单台终端每分钟几百条会话，不清就是每天几十万行、查询越来越慢，
     * 所以按天分批删（每批 5000 行），避免大事务把写入锁住。
     */
    @Scheduled(cron = "0 10 2 * * ?")
    public void purgeExpiredEvents() {
        if (eventRetentionDays <= 0) return;
        LocalDateTime threshold = LocalDateTime.now().minusDays(eventRetentionDays);
        int total = 0;
        for (int round = 0; round < 40; round++) {
            int deleted = hostAssetRecordMapper.purgeExpiredEvents(threshold, 5000);
            total += deleted;
            if (deleted < 5000) break;
        }
        if (total > 0) {
            log.info("清理 {} 天前的流量/DNS 事件 {} 条", eventRetentionDays, total);
        }
    }

    private void upsertAsset(String agentId, String type, Map<String, Object> item, LocalDateTime syncTime) {
        String fingerprint = buildFingerprint(type, item);
        HostAssetRecord record = hostAssetRecordMapper.selectOne(
                new LambdaQueryWrapper<HostAssetRecord>()
                        .eq(HostAssetRecord::getAgentId, agentId)
                        .eq(HostAssetRecord::getAssetType, type)
                        .eq(HostAssetRecord::getAssetFingerprint, fingerprint));

        if (record == null) {
            record = new HostAssetRecord();
            record.setAgentId(agentId);
            record.setAssetType(type);
            record.setAssetFingerprint(fingerprint);
            record.setFirstSeen(syncTime);
        }

        record.setStatus("ACTIVE");
        record.setLastUpdated(syncTime);
        try {
            record.setAssetData(objectMapper.writeValueAsString(item));
        } catch (Exception e) {
            log.error("Failed to serialize asset data", e);
        }

        if (record.getId() == null) {
            hostAssetRecordMapper.insert(record);
        } else {
            hostAssetRecordMapper.updateById(record);
        }
    }

    private void removeAsset(String agentId, String type, Map<String, Object> item, LocalDateTime syncTime) {
        String fingerprint = buildFingerprint(type, item);
        HostAssetRecord record = hostAssetRecordMapper.selectOne(
                new LambdaQueryWrapper<HostAssetRecord>()
                        .eq(HostAssetRecord::getAgentId, agentId)
                        .eq(HostAssetRecord::getAssetType, type)
                        .eq(HostAssetRecord::getAssetFingerprint, fingerprint));
        if (record != null && "ACTIVE".equals(record.getStatus())) {
            record.setStatus("INACTIVE");
            record.setLastUpdated(syncTime);
            hostAssetRecordMapper.updateById(record);
        }
    }

    private String buildFingerprint(String type, Map<String, Object> item) {
        if ("PROCESS".equals(type)) {
            return item.get("pid") + "|" + item.get("name") + "|" + item.get("createTime");
        } else if ("NETWORK".equals(type)) {
            return item.get("protocol") + "|" + item.get("localAddr") + "|" + item.get("remoteAddr") + "|"
                    + item.get("pid");
        } else if ("SOFTWARE".equals(type)) {
            return item.get("name") + "|" + item.get("version");
        } else if ("USB".equals(type)) {
            // For USB, add timestamp to the fingerprint if we want to record every plug
            // event
            // Or just keep deviceId if we want to track "Last Seen" for that unique device
            // To record "Plug-in history", the agent should ideally provide a unique
            // session or timestamp
            String base = String.valueOf(item.getOrDefault("deviceId", ""));
            String ts = String.valueOf(item.getOrDefault("lastSeen", ""));
            return ts.isEmpty() ? base : base + "|" + ts;
        } else if ("LOGIN".equals(type)) {
            return item.get("userName") + "|" + item.get("terminal") + "|" + item.get("loginTime");
        } else if ("TRAFFIC".equals(type)) {
            String base = item.get("srcIp") + "|" + item.get("srcPort") + "|" + item.get("dstIp") + "|" + item.get("dstPort") + "|"
                    + item.get("protocol");
            String ts = String.valueOf(item.getOrDefault("timestamp", ""));
            return ts.isEmpty() ? base : base + "|" + ts;
        } else if ("DNS".equals(type)) {
            String base = String.valueOf(item.getOrDefault("querydnsname", ""));
            String ts = String.valueOf(item.getOrDefault("timestamp", ""));
            return ts.isEmpty() ? base : base + "|" + ts;
        } else if ("INTRUSION_REPORT".equals(type)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) item.get("summary");
            return summary != null ? String.valueOf(summary.get("scanTime")) : String.valueOf(item.hashCode());
        }
        return String.valueOf(item.hashCode());
    }

    /**
     * Delete INACTIVE records older than 30 days
     */
    @Scheduled(cron = "0 0 2 * * ?") // 每天凌晨2点执行
    public void cleanupOldRecords() {
        LocalDateTime threshold = LocalDateTime.now().minusDays(30);
        int deleted = hostAssetRecordMapper.deleteInactiveBefore(threshold);
        log.info("Cleaned up {} old inactive host_asset_record entries before {}", deleted, threshold);
    }

    /** 按资产类型统计 ACTIVE 记录数（SQL 聚合，供轻量摘要使用） */
    public java.util.List<java.util.Map<String, Object>> countActiveByType(String agentId) {
        return hostAssetRecordMapper.countActiveByType(agentId);
    }

    public List<HostAssetRecord> getCurrentSnapshot(String agentId) {        return hostAssetRecordMapper.selectList(new LambdaQueryWrapper<HostAssetRecord>()
                .eq(HostAssetRecord::getAgentId, agentId)
                .eq(HostAssetRecord::getStatus, "ACTIVE"));
    }

    /**
     * 资产详情用的库存快照：排除追加型事件（TRAFFIC/DNS）与单独加载的事件（USB/LOGIN）。
     *
     * 为什么必须排除：这些记录同样是 status=ACTIVE，一台终端累积下来有十几万条，
     * 全查出来再在 Java 里 filter 掉，光传输就 3~7 秒，还把堆内存顶上去。
     * 详情页需要的进程/端口/软件只有千级。
     */
    public List<HostAssetRecord> getInventorySnapshot(String agentId) {
        return hostAssetRecordMapper.selectList(new LambdaQueryWrapper<HostAssetRecord>()
                .eq(HostAssetRecord::getAgentId, agentId)
                .eq(HostAssetRecord::getStatus, "ACTIVE")
                .notIn(HostAssetRecord::getAssetType, "TRAFFIC", "DNS", "USB", "LOGIN"));
    }

    /**
     * Gets active inventory + recent events for USB/LOGIN/TRAFFIC
     */
    public List<HostAssetRecord> getDetailedSnapshot(String agentId) {
        // 1. Get all ACTIVE records (Processes, Software, Network etc.)
        return hostAssetRecordMapper.selectList(new LambdaQueryWrapper<HostAssetRecord>()
                .eq(HostAssetRecord::getAgentId, agentId)
                .eq(HostAssetRecord::getStatus, "ACTIVE"));
    }

    public List<HostAssetRecord> getRecentEvents(String agentId, String type, int limit) {
        return hostAssetRecordMapper.selectList(new LambdaQueryWrapper<HostAssetRecord>()
                .eq(HostAssetRecord::getAgentId, agentId)
                .eq(HostAssetRecord::getAssetType, type)
                .orderByDesc(HostAssetRecord::getLastUpdated)
                .last("LIMIT " + limit));
    }

    /** 外联对端聚合：按采集批次统计，用于判断是否存在固定周期的外联（心跳） */
    public List<Map<String, Object>> aggregateTrafficPeers(String agentId, int hours, int minBatches, int limit) {
        LocalDateTime since = LocalDateTime.now().minusHours(Math.max(1, Math.min(hours, 168)));
        return hostAssetRecordMapper.aggregateTrafficPeers(agentId, since,
                Math.max(1, minBatches), Math.max(1, Math.min(limit, 50)));
    }

    /** 时间窗内的采集批次数（算覆盖率的分母） */
    public int countTrafficBatches(String agentId, int hours) {
        LocalDateTime since = LocalDateTime.now().minusHours(Math.max(1, Math.min(hours, 168)));
        return hostAssetRecordMapper.countTrafficBatches(agentId, since);
    }

    public List<HostAssetRecord> getTimelineSnapshot(String agentId, LocalDateTime timestamp) {
        return hostAssetRecordMapper.selectList(new LambdaQueryWrapper<HostAssetRecord>()
                .eq(HostAssetRecord::getAgentId, agentId)
                .le(HostAssetRecord::getFirstSeen, timestamp)
                .ge(HostAssetRecord::getLastUpdated, timestamp));
    }

    public List<HostAssetRecord> findHistoryByQuery(String agentId, String assetType, LocalDateTime startTime,
            LocalDateTime endTime) {
        LambdaQueryWrapper<HostAssetRecord> query = new LambdaQueryWrapper<HostAssetRecord>()
                .eq(HostAssetRecord::getAgentId, agentId)
                .ge(HostAssetRecord::getLastUpdated, startTime)
                .le(HostAssetRecord::getLastUpdated, endTime)
                .orderByDesc(HostAssetRecord::getLastUpdated)
                // 时间范围查询必须封顶：一天的全量 TRAFFIC 有十几万行，
                // 不分页拉全量会返回 15MB JSON，浏览器解析直接卡死（实测 15.7MB / 7.6s）。
                .last("LIMIT 1000");
        if (assetType != null) {
            query.eq(HostAssetRecord::getAssetType, assetType);
        }
        return hostAssetRecordMapper.selectList(query);
    }

    public void processRawEventData(String agentId, String type, Map<String, Object> eventData) {
        if (!isEventAsset(type) && !"PROCESS".equals(type) && !"NETWORK".equals(type) && !"SOFTWARE".equals(type)) {
            return; // Not an asset/snapshot type we track
        }
        
        String reportType = (String) eventData.getOrDefault("reportType", "FULL");
        List<Map<String, Object>> items = extractItemsFromEventData(type, eventData);
        
        if (items == null || items.isEmpty()) {
            log.debug("processRawEventData: 未提取到有效 items, agentId={}, type={}, 跳过同步", agentId, type);
            return;
        }
        
        SyncAssetRequest request = new SyncAssetRequest();
        request.setAgentId(agentId);
        request.setAssetType(type);
        request.setReportType(reportType);
        request.setItems(items);
        
        this.syncAssets(request);
    }
    
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractItemsFromEventData(String eventType, Map<String, Object> data) {
        String[] candidateKeys;
        switch (eventType != null ? eventType : "") {
            case "PROCESS": candidateKeys = new String[] { "processes", "items" }; break;
            case "NETWORK": candidateKeys = new String[] { "ports", "items" }; break;
            case "TRAFFIC": candidateKeys = new String[] { "connections", "items" }; break;
            case "DNS": candidateKeys = new String[] { "dns", "items" }; break;
            case "LOGIN": candidateKeys = new String[] { "logins", "items" }; break;
            case "INTRUSION_REPORT": return List.of(data);
            default: candidateKeys = new String[] { "items", "softwares", "usb_devices", "processes", "ports", "connections", "logins" }; break;
        }

        for (String key : candidateKeys) {
            Object raw = data.get(key);
            if (raw instanceof List) {
                return (List<Map<String, Object>>) raw;
            }
        }
        log.debug("未能从 eventType={} 的数据中提取 items, keys={}", eventType, data.keySet());
        return null;
    }
}
