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

    /**
     * 单次上报的条数上限。
     * TRAFFIC 提到 2000：探针侧 MAX_FLOWS 是 200，两者不一致时上限低的那个在起作用，
     * 300 会让探针多采的 200~300 条被静默丢弃。2000 与查询侧上限一致，
     * 写入侧走批量 INSERT IGNORE（每批 200），实测 2000 条约 300ms，不影响探针 15s 预算。
     * DNS 保持 200：域名去重后本来就只有几十条。
     */
    private static final int TRAFFIC_MAX_ITEMS = 2000;
    private static final int DNS_MAX_ITEMS = 200;

    private static final int BATCH_SIZE = 200;

    /**
     * USB 列表里不该出现的设备名片段（小写比对，中英双语）。
     *
     * 为什么服务端还要再过滤一遍：探针侧已经做了存储类判定，但线上仍有大量
     * 2.3.x/2.4.x 存量探针在跑，它们不会自动升级到带过滤的版本。只靠探针过滤，
     * 一旦这些终端重新上报，迁移脚本刚清干净的噪声就会重新长回来——而且
     * 表现为"上线当时是好的，过几天又出现主机控制器"，很难归因。
     * 放在落库前拦截是唯一稳定的位置：探针新旧都能覆盖。
     */
    private static final String[] USB_NOISE_NAME_PATTERNS = {
            "host controller", "root hub", "composite device",
            "主机控制器", "根集线器", "复合设备", "主机路由器", "根路由器",
            "generic usb hub", "usb hub", "usb 集线器", "集线器",
            "ses device", "ses_device", "usb4", "thunderbolt", "雷电",
    };

    @org.springframework.beans.factory.annotation.Value("${xdr.asset.event-retention-days:7}")
    private int eventRetentionDays;

    private final HostAssetRecordMapper hostAssetRecordMapper;
    private final ObjectMapper objectMapper;

    private boolean isEventAsset(String type) {
        return "USB".equals(type) || "LOGIN".equals(type) || "TRAFFIC".equals(type) || "INTRUSION_REPORT".equals(type) || "DNS".equals(type);
    }

    /**
     * 判断一条 USB 记录是否应该入库。
     *
     * 与探针侧 collector/extra_collectors.py 的 _is_storage_usb 保持同一口径，
     * 但不能共用代码（跨语言），所以判定顺序刻意写成完全一致，便于对拍：
     *   1) deviceId 必须是 USB 总线前缀，排掉 SCSI\ / PCI\ / NVME\ 内置盘与主控
     *   2) 名称命中噪声黑名单（集线器/主机控制器/复合设备/SES 附属接口）
     *   3) USBSTOR\ 下只放行 Disk& 与 CdRom&——Other& 是同一块盘的 SES 附属接口，
     *      放过去会让一块移动硬盘在列表里出现两行
     *   4) USB\ 前缀要求 class 明确是 diskdrive / cdrom / usbstor
     */
    private boolean keepUsb(String deviceId, String name, String className) {
        String did = deviceId == null ? "" : deviceId.trim().toLowerCase();
        String nameL = name == null ? "" : name.trim().toLowerCase();
        String cls = className == null ? "" : className.trim().toLowerCase();

        boolean usbBus = did.startsWith("usbstor\\") || did.startsWith("usb\\") || did.startsWith("usb:");
        if (!usbBus) return false;

        for (String p : USB_NOISE_NAME_PATTERNS) {
            if (nameL.contains(p)) return false;
        }

        if (did.startsWith("usbstor\\")) {
            String sub = did.substring("usbstor\\".length());
            int cut = sub.indexOf('\\');
            if (cut >= 0) sub = sub.substring(0, cut);
            return sub.startsWith("disk&") || sub.startsWith("cdrom&");
        }
        return "diskdrive".equals(cls) || "cdrom".equals(cls) || "usbstor".equals(cls);
    }

    /** 从上报条目里过滤掉 USB 噪声；非 USB 类型原样返回 */
    private List<Map<String, Object>> filterUsbNoise(String type, String agentId, List<Map<String, Object>> items) {
        if (!"USB".equals(type) || items == null || items.isEmpty()) return items;
        List<Map<String, Object>> kept = new ArrayList<>(items.size());
        int dropped = 0;
        for (Map<String, Object> item : items) {
            if (item == null) continue;
            String deviceId = String.valueOf(item.getOrDefault("deviceId", ""));
            String name = String.valueOf(item.getOrDefault("name", ""));
            String cls = String.valueOf(item.getOrDefault("class", ""));
            if (keepUsb(deviceId, name, cls)) {
                kept.add(item);
            } else {
                dropped++;
                if (dropped <= 3) {
                    log.debug("丢弃非存储类 USB 设备 agent={} name={} deviceId={}", agentId, name, deviceId);
                }
            }
        }
        if (dropped > 0) {
            log.info("USB 存储类过滤 agent={} 收到={} 保留={} 丢弃={}", agentId, items.size(), kept.size(), dropped);
        }
        return kept;
    }

    @Transactional(rollbackFor = Exception.class)
    public void syncAssets(SyncAssetRequest request) {
        String agentId = request.getAgentId();
        String type = request.getAssetType();
        String reportType = request.getReportType(); // FULL or INCREMENTAL
        List<Map<String, Object>> items = request.getItems();

        // USB 存储类过滤要在"空判定"之前做：旧探针可能一次只报了主机控制器，
        // 过滤后为空等价于"没插过存储设备"，不该再走后面的失活逻辑。
        items = filterUsbNoise(type, agentId, items);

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
     *
     * 当前只清 TRAFFIC。DNS 按用户决策"先保留"，理由见 Mapper 上 purgeExpiredEvents 的注释：
     * DNS 数据量小且是长期域名回溯的唯一来源，滚掉就查不回来了。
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
            log.info("清理 {} 天前的流量事件 {} 条（DNS 按策略保留不清理）", eventRetentionDays, total);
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
        // USB 归并后不再"每次插拔一行"，插拔次数只能靠这个计数体现。
        // 只有"上一状态不是 CONNECTED、本次是 CONNECTED"才算一次新的插入，
        // 否则同一块盘连续上报 100 轮就会被算成插了 100 次。
        if ("USB".equals(type)) {
            item.put("insertCount", nextInsertCount(record, item));
        }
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

    /**
     * 计算 USB 设备的累计插入次数。
     *
     * 判定规则：只有当「上一次落库的状态」不是 CONNECTED、而本次是 CONNECTED 时才 +1。
     * 这样同一块盘连续插着上报 100 轮仍然只算 1 次，拔出再插入才算第 2 次。
     *
     * 为什么读旧 assetData 而不是用内存标记：探针会重启、服务会重启，
     * 内存态一律不可靠，唯一可信的是库里上一轮的快照。
     */
    private int nextInsertCount(HostAssetRecord record, Map<String, Object> item) {
        boolean nowConnected = "CONNECTED".equals(String.valueOf(item.get("status")));
        int prevCount = 0;
        boolean wasConnected = false;

        if (record.getAssetData() != null && !record.getAssetData().isEmpty()) {
            try {
                Map<String, Object> prev = objectMapper.readValue(
                        record.getAssetData(),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                Object c = prev.get("insertCount");
                if (c instanceof Number n) {
                    prevCount = n.intValue();
                }
                wasConnected = "CONNECTED".equals(String.valueOf(prev.get("status")));
            } catch (Exception e) {
                // 旧数据（迁移前没有 insertCount 字段）解析失败就按 0 起算，不阻断写入
                log.debug("解析 USB 历史快照失败，插入次数从 0 起算: {}", e.getMessage());
            }
        }

        if (nowConnected && !wasConnected) {
            return prevCount + 1;
        }
        // 本次是 HISTORY 时不要清零：否则拔掉设备后次数归零，运维就看不到历史插过几次
        return prevCount;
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

    /**
     * 去掉 "host:port" 里的端口，只留 host。
     *
     * 为什么不用 lastIndexOf(':') 一刀切：IPv6 地址本身就带冒号。
     *   "192.168.0.105:6265"  → 192.168.0.105
     *   "[::1]:8080"          → ::1     （带方括号的 IPv6，端口在括号外）
     *   "::1"                 → ::1     （无端口的裸 IPv6，不能误切成 "::"）
     *   "fe80::1%eth0:443"    → fe80::1%eth0
     *
     * 判据：冒号多于一个且不以 ']' 结尾 → 视为裸 IPv6，原样返回。
     * 这类地址在库里本来就不该被截断，截断反而会把不同主机归并成同一指纹。
     */
    private static String stripPort(String addr) {
        if (addr == null) {
            return "null";
        }
        String s = addr.trim();
        if (s.isEmpty()) {
            return "";
        }
        if (s.startsWith("[")) {
            // [ipv6]:port 或 [ipv6]
            int end = s.indexOf(']');
            return end > 0 ? s.substring(1, end) : s;
        }
        int firstColon = s.indexOf(':');
        if (firstColon < 0) {
            return s;
        }
        // 单个冒号：host:port
        if (firstColon == s.lastIndexOf(':')) {
            return s.substring(0, firstColon);
        }
        // 多个冒号：裸 IPv6（可能是 fe80::1%eth0 这种带 scope 的），不截断
        return s;
    }

    private String buildFingerprint(String type, Map<String, Object> item) {
        if ("PROCESS".equals(type)) {
            return item.get("pid") + "|" + item.get("name") + "|" + item.get("createTime");
        } else if ("NETWORK".equals(type)) {
            // 指纹必须剔除本地源端口，否则每条短连接都是一条新"资产"。
            //
            // 原实现直接拼 localAddr，而它是 "192.168.0.105:6265" 这种带源端口的形态。
            // 源端口是内核为新连接随机分配的，同一个进程连同一个远端，每次建连端口都不同，
            // 于是「协议+本地地址+远端地址+pid」这个组合每轮都变 —— upsert 永远查不到旧记录，
            // 全靠 INSERT 堆新行。线上实测：39,216 条 NETWORK 里有 38,147 条是 INACTIVE，
            // 而唯一的「remoteAddr+pid」组合只有 12,694 个，即 3 倍冗余，且每天还在涨。
            //
            // 归并键改为「协议|本地IP|远端地址|pid」：本地只留 IP（丢掉源端口），
            // 远端保留完整 host:port（服务端口是稳定的、也是判断"连了哪个服务"的关键）。
            return item.get("protocol") + "|" + stripPort(String.valueOf(item.get("localAddr"))) + "|"
                    + item.get("remoteAddr") + "|" + item.get("pid");
        } else if ("SOFTWARE".equals(type)) {
            return item.get("name") + "|" + item.get("version");
        } else if ("USB".equals(type)) {
            // USB 必须是「按设备归并」，不能带时间戳。
            //
            // 原实现把 lastSeen 拼进指纹，探针每轮采集都刷新 lastSeen，于是同一个 U 盘
            // 每轮都算"新记录"。线上实测 AGENT-85CE3753 的 11 个设备被写成 2,805 条
            // （255 倍放大），全库 4,740 条实际只对应约 50 台设备。
            // 归并后一条设备一行，插拔次数靠 insertCount 累加，而不是靠行数堆。
            String deviceId = String.valueOf(item.getOrDefault("deviceId", ""));
            if (!deviceId.isEmpty() && !"null".equals(deviceId)) {
                return deviceId;
            }
            // 兜底：deviceId 缺失（旧版本探针/异常数据）时不能返回空串，
            // 否则该终端所有此类设备会共用空指纹、被归并成同一条记录，互相覆盖。
            // 用 name+class 做次级标识，至少保证不同设备分开。
            String fallback = String.valueOf(item.getOrDefault("name", "")) + "|"
                    + String.valueOf(item.getOrDefault("class", ""));
            log.warn("USB 记录缺少 deviceId，降级用 name|class 作指纹: {}", fallback);
            return "noDevId:" + fallback;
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
                // 上限取 2000：实测 2000 行约 1.5MB / 0.9s，仍在可接受区间；
                // 再往上翻倍就接近 3MB，前端表格渲染开始明显掉帧。
                .last("LIMIT 2000");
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
