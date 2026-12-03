package com.xdr.baseline.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.baseline.client.ThreatServiceClient;
import com.xdr.baseline.mapper.BaselineDiffMapper;
import com.xdr.baseline.mapper.BaselineItemMapper;
import com.xdr.baseline.mapper.BaselineMapper;
import com.xdr.baseline.model.Baseline;
import com.xdr.baseline.model.BaselineDiff;
import com.xdr.baseline.model.BaselineItem;
import com.xdr.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BaselineService {

    private final BaselineMapper baselineMapper;
    private final BaselineItemMapper baselineItemMapper;
    private final BaselineDiffMapper baselineDiffMapper;
    private final ObjectMapper objectMapper;
    private final com.xdr.baseline.client.AssetServiceClient assetServiceClient;
    private final ThreatServiceClient threatServiceClient;

    private static final double FREQUENCY_THRESHOLD = 0.5; // 50% occurrence threshold

    /** 相同偏差的告警冷却时间，避免持续偏差每轮都生成告警 */
    private static final long ALERT_COOLDOWN_MINUTES = 30;

    /**
     * S-BL-001/002/003: 启动基线学习
     */
    public Baseline startLearning(String agentId, String type, int durationHours) {
        // 检查是否已存在学习中的基线
        Baseline existing = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "LEARNING"));
        if (existing != null) {
            throw new BusinessException("该Agent的" + type + "基线正在学习中");
        }

        Baseline baseline = new Baseline();
        baseline.setAgentId(agentId);
        baseline.setType(type);
        baseline.setStatus("LEARNING");
        baseline.setVersion(1);
        baseline.setLearningStart(LocalDateTime.now());
        baseline.setLearningEnd(LocalDateTime.now().plusHours(durationHours));
        baseline.setLearningDurationHours(durationHours);
        baselineMapper.insert(baseline);
        return baseline;
    }

    /**
     * S-BL-004: 导入当前系统快照为基线
     */
    @Transactional
    public Baseline importBaseline(String agentId, String type, List<Map<String, Object>> items) {
        Baseline baseline = getOrCreateBaseline(agentId, type);
        baseline.setStatus("PENDING_REVIEW");
        baselineMapper.updateById(baseline);

        saveItems(baseline.getId(), type, items);
        return baseline;
    }

    /**
     * S-BL-010: 获取基线列表(分页演示，Phase 2 暂做全量)
     */
    public List<Baseline> listBaselines(String type, String unitLevel1, String unitLevel2, String unitLevel3, String unitLevel4, String responsiblePerson) {
        LambdaQueryWrapper<Baseline> query = buildBaselineQuery(type, unitLevel1, unitLevel2, unitLevel3,
                unitLevel4, responsiblePerson);
        query.orderByDesc(Baseline::getLearningEnd);
        return baselineMapper.selectList(query);
    }

    /** 分页版基线列表：列表页使用，避免一次加载全部基线 */
    public com.xdr.common.dto.PageResponse<Baseline> listBaselinesPage(String type, String unitLevel1,
            String unitLevel2, String unitLevel3, String unitLevel4, String responsiblePerson,
            int page, int size) {
        LambdaQueryWrapper<Baseline> query = buildBaselineQuery(type, unitLevel1, unitLevel2, unitLevel3,
                unitLevel4, responsiblePerson);
        query.orderByDesc(Baseline::getLearningEnd);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Baseline> p =
                baselineMapper.selectPage(
                        new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, Math.min(size, 200)),
                        query);
        return com.xdr.common.dto.PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /** 筛选条件单点维护 */
    private LambdaQueryWrapper<Baseline> buildBaselineQuery(String type, String unitLevel1,
            String unitLevel2, String unitLevel3, String unitLevel4, String responsiblePerson) {
        LambdaQueryWrapper<Baseline> query = new LambdaQueryWrapper<>();
        if (type != null && !type.isEmpty() && !"ALL".equals(type)) {
            query.eq(Baseline::getType, type);
        }
        if (unitLevel1 != null && !unitLevel1.isEmpty()) {
            query.eq(Baseline::getUnitLevel1, unitLevel1);
        }
        if (unitLevel2 != null && !unitLevel2.isEmpty()) {
            query.eq(Baseline::getUnitLevel2, unitLevel2);
        }
        if (unitLevel3 != null && !unitLevel3.isEmpty()) {
            query.eq(Baseline::getUnitLevel3, unitLevel3);
        }
        if (unitLevel4 != null && !unitLevel4.isEmpty()) {
            query.eq(Baseline::getUnitLevel4, unitLevel4);
        }
        if (responsiblePerson != null && !responsiblePerson.isEmpty()) {
            query.eq(Baseline::getResponsiblePerson, responsiblePerson);
        }
        return query;
    }

    private void saveItems(String baselineId, String type, List<Map<String, Object>> items) {
        // 清除旧的基线项
        baselineItemMapper.delete(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, baselineId));

        // 插入新的基线项
        for (Map<String, Object> item : items) {
            BaselineItem bi = new BaselineItem();
            bi.setBaselineId(baselineId);
            bi.setItemKey(buildItemKey(type, item));
            try {
                bi.setItemData(objectMapper.writeValueAsString(item));
            } catch (Exception e) {
                throw new BusinessException("基线数据序列化失败");
            }
            baselineItemMapper.insert(bi);
        }
    }

    /**
     * S-BL-009: 时序频率分析学习 (Phase 6 核心)
     */
    @Transactional
    public void learnFromHistory(String agentId, String type) {
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "LEARNING"));

        if (baseline == null)
            return;

        LocalDateTime startTime = baseline.getLearningStart();
        LocalDateTime endTime = LocalDateTime.now();

        // 1. 获取历史记录
        List<Map<String, Object>> rawRecords = assetServiceClient.getAssetHistory(agentId, type, startTime, endTime);
        if (rawRecords.isEmpty())
            return;

        // 2. 按时间戳分组 (模拟快照次数)
        Map<String, List<Map<String, Object>>> snapshots = new HashMap<>();
        for (Map<String, Object> record : rawRecords) {
            String updateTime = (String) record.get("lastUpdated");
            if (updateTime != null) {
                snapshots.computeIfAbsent(updateTime, k -> new ArrayList<>()).add(record);
            }
        }

        int totalSnapshots = snapshots.size();
        if (totalSnapshots == 0)
            return;

        // 3. 统计每个项的出现频率
        Map<String, Integer> keyCountMap = new HashMap<>();
        Map<String, Map<String, Object>> keyDataMap = new HashMap<>();

        for (List<Map<String, Object>> snapshotItems : snapshots.values()) {
            Set<String> keysInSnapshot = new HashSet<>();
            for (Map<String, Object> itemRecord : snapshotItems) {
                try {
                    String assetDataStr = (String) itemRecord.get("assetData");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = objectMapper.readValue(assetDataStr, Map.class);
                    String key = buildItemKey(type, data);
                    keysInSnapshot.add(key);
                    keyDataMap.put(key, data);
                } catch (Exception ignored) {
                }
            }
            for (String key : keysInSnapshot) {
                keyCountMap.put(key, keyCountMap.getOrDefault(key, 0) + 1);
            }
        }

        // 4. 筛选高频项
        List<Map<String, Object>> filteredItems = new ArrayList<>();
        for (var entry : keyCountMap.entrySet()) {
            double frequency = (double) entry.getValue() / totalSnapshots;
            if (frequency >= FREQUENCY_THRESHOLD) {
                filteredItems.add(keyDataMap.get(entry.getKey()));
            }
        }

        // 5. 更新基线
        saveItems(baseline.getId(), type, filteredItems);
        baseline.setStatus("PENDING_REVIEW");
        baseline.setLearningEnd(endTime);
        baselineMapper.updateById(baseline);

        log.info("Baseline learning completed for {} types {}. total snapshots: {}, items: {}",
                agentId, type, totalSnapshots, filteredItems.size());
    }

    /**
     * S-BL-008: 基线比对并触发告警（管理端手动触发）
     */
    @Transactional
    public Map<String, Object> compare(String agentId, String type, List<Map<String, Object>> currentData) {
        Baseline baseline = requireActiveBaseline(agentId, type);
        DiffResult result = doCompare(baseline, type, currentData);
        recordDiff(baseline, type, result, !result.added.isEmpty());
        return result.toMap(agentId, type);
    }

    /**
     * Agent 快照比对：由 Agent 定期上报当前全量状态，服务端统一比对、落库、按需告警。
     * 比对键只在本类维护，避免 Agent 与服务端各写一套导致永久全量偏差。
     * 基线尚未生效时返回 NO_BASELINE 而不抛错，避免 Agent 反复重试。
     */
    @Transactional
    public Map<String, Object> snapshotCompare(String agentId, String type, List<Map<String, Object>> currentData) {
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "ACTIVE")
                        .orderByDesc(Baseline::getVersion)
                        .last("LIMIT 1"));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("type", type);

        if (baseline == null) {
            resp.put("status", "NO_BASELINE");
            resp.put("totalDiff", 0);
            return resp;
        }

        DiffResult result = doCompare(baseline, type, currentData);
        boolean shouldAlert = !result.added.isEmpty() && shouldAlert(agentId, type, result.totalDiff());
        recordDiff(baseline, type, result, shouldAlert);

        resp.put("status", "OK");
        resp.put("baselineVersion", baseline.getVersion());
        resp.put("added", result.added.size());
        resp.put("removed", result.removed.size());
        resp.put("modified", result.modified.size());
        resp.put("totalDiff", result.totalDiff());
        resp.put("alerted", shouldAlert);
        return resp;
    }

    /** 当前生效基线的类型清单（Agent 用来判断需要上报哪些快照） */
    public Map<String, Object> getActiveTypes(String agentId) {
        List<Baseline> baselines = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getStatus, "ACTIVE"));

        Map<String, Object> types = new LinkedHashMap<>();
        for (Baseline b : baselines) {
            Long itemCount = baselineItemMapper.selectCount(
                    new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, b.getId()));
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("version", b.getVersion() == null ? 1 : b.getVersion());
            meta.put("itemCount", itemCount == null ? 0 : itemCount);
            meta.put("baselineId", b.getId());
            types.put(b.getType(), meta);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("types", types);
        return resp;
    }

    /** 最近的比对记录（供偏差趋势 / Visual Diff 使用） */
    public List<BaselineDiff> listDiffs(String agentId, String type, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        LambdaQueryWrapper<BaselineDiff> query = new LambdaQueryWrapper<BaselineDiff>()
                .eq(BaselineDiff::getAgentId, agentId)
                .orderByDesc(BaselineDiff::getCollectedAt)
                .last("LIMIT " + safeLimit);
        if (type != null && !type.isEmpty() && !"ALL".equals(type)) {
            query.eq(BaselineDiff::getType, type);
        }
        return baselineDiffMapper.selectList(query);
    }

    private Baseline requireActiveBaseline(String agentId, String type) {
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "ACTIVE")
                        .orderByDesc(Baseline::getVersion)
                        .last("LIMIT 1"));
        if (baseline == null) {
            throw new BusinessException("未找到生效的" + type + "基线");
        }
        return baseline;
    }

    /** 比对核心：新增 / 缺失 / 修改 */
    private DiffResult doCompare(Baseline baseline, String type, List<Map<String, Object>> currentData) {
        List<BaselineItem> baselineItems = baselineItemMapper.selectList(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, baseline.getId()));

        Map<String, String> baselineMap = baselineItems.stream()
                .collect(Collectors.toMap(BaselineItem::getItemKey, BaselineItem::getItemData, (a, b) -> a));

        Map<String, Map<String, Object>> currentMap = new HashMap<>();
        for (Map<String, Object> item : currentData) {
            currentMap.put(buildItemKey(type, item), item);
        }

        DiffResult result = new DiffResult();

        // 新增：当前有、基线无 —— 基线偏离的关键信号
        for (var entry : currentMap.entrySet()) {
            if (!baselineMap.containsKey(entry.getKey())) {
                result.added.add(entry.getValue());
            }
        }

        // 缺失与修改
        for (var entry : baselineMap.entrySet()) {
            if (!currentMap.containsKey(entry.getKey())) {
                try {
                    result.removed.add(objectMapper.readValue(entry.getValue(), Map.class));
                } catch (Exception ignored) {
                }
            } else {
                try {
                    Map<String, Object> baselineData = objectMapper.readValue(entry.getValue(), Map.class);
                    Map<String, Object> currentVal = currentMap.get(entry.getKey());
                    if (!baselineData.equals(currentVal)) {
                        Map<String, Object> diff = new LinkedHashMap<>();
                        diff.put("baseline", baselineData);
                        diff.put("current", currentVal);
                        result.modified.add(diff);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return result;
    }

    /** 相同偏差在冷却窗口内不重复告警 */
    private boolean shouldAlert(String agentId, String type, int totalDiff) {
        BaselineDiff last = baselineDiffMapper.selectOne(
                new LambdaQueryWrapper<BaselineDiff>()
                        .eq(BaselineDiff::getAgentId, agentId)
                        .eq(BaselineDiff::getType, type)
                        .orderByDesc(BaselineDiff::getCollectedAt)
                        .last("LIMIT 1"));
        if (last == null) {
            return true;
        }
        if (last.getTotalDiff() == null || last.getTotalDiff() != totalDiff) {
            return true;
        }
        LocalDateTime lastTime = last.getCollectedAt() != null ? last.getCollectedAt() : last.getCreatedAt();
        return lastTime == null || lastTime.isBefore(LocalDateTime.now().minusMinutes(ALERT_COOLDOWN_MINUTES));
    }

    /** 落库比对结果，必要时通知威胁服务生成告警 */
    private void recordDiff(Baseline baseline, String type, DiffResult result, boolean notify) {
        BaselineDiff record = new BaselineDiff();
        record.setAgentId(baseline.getAgentId());
        record.setBaselineId(baseline.getId());
        record.setType(type);
        record.setAddedCount(result.added.size());
        record.setRemovedCount(result.removed.size());
        record.setModifiedCount(result.modified.size());
        record.setTotalDiff(result.totalDiff());
        record.setCollectedAt(LocalDateTime.now());
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("added", result.added);
            detail.put("removed", result.removed);
            detail.put("modified", result.modified);
            record.setDetail(objectMapper.writeValueAsString(detail));
        } catch (Exception e) {
            log.warn("基线差异明细序列化失败: agent={} type={}", baseline.getAgentId(), type);
        }
        baselineDiffMapper.insert(record);

        log.info("基线比对完成: agent={} type={} added={} removed={} modified={} alerted={}",
                baseline.getAgentId(), type, result.added.size(), result.removed.size(),
                result.modified.size(), notify);

        if (notify) {
            threatServiceClient.reportBaselineDiff(baseline.getAgentId(), type,
                    result.added, result.removed, result.modified, result.totalDiff());
        }
    }

    /** 比对结果载体 */
    private static class DiffResult {
        private final List<Map<String, Object>> added = new ArrayList<>();
        private final List<Map<String, Object>> removed = new ArrayList<>();
        private final List<Map<String, Object>> modified = new ArrayList<>();

        int totalDiff() {
            return added.size() + removed.size() + modified.size();
        }

        Map<String, Object> toMap(String agentId, String type) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("agentId", agentId);
            resp.put("type", type);
            resp.put("added", added);
            resp.put("removed", removed);
            resp.put("modified", modified);
            resp.put("totalDiff", totalDiff());
            return resp;
        }
    }

    /**
     * S-BL-007: 审核基线（通过）
     */
    @Transactional
    public Baseline approveBaseline(String agentId, String type) {
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "PENDING_REVIEW"));
        if (baseline == null)
            throw new BusinessException("未找到待审核的基线");
        baseline.setStatus("ACTIVE");
        baselineMapper.updateById(baseline);
        return baseline;
    }

    /** 查询基线 */
    public Baseline getBaseline(String agentId, String type) {
        return baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .orderByDesc(Baseline::getVersion)
                        .last("LIMIT 1"));
    }

    /** 查询基线项列表 */
    public List<BaselineItem> getBaselineItems(String baselineId) {
        return baselineItemMapper.selectList(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, baselineId));
    }

    /**
     * S-BL-011: 基线统计（真实数据）
     * 汇总 ACTIVE 基线数量、最近 7 天偏差总量、各类型最近一次偏差。
     */
    public Map<String, Object> getBaselineStats(String agentId) {
        List<Baseline> baselines = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getStatus, "ACTIVE"));

        Map<String, Integer> details = new LinkedHashMap<>();
        for (Baseline b : baselines) {
            details.put(b.getType(), 0);
        }

        LocalDateTime since = LocalDateTime.now().minusDays(7);
        List<BaselineDiff> recent = baselineDiffMapper.selectList(
                new LambdaQueryWrapper<BaselineDiff>()
                        .eq(BaselineDiff::getAgentId, agentId)
                        .ge(BaselineDiff::getCollectedAt, since)
                        .orderByDesc(BaselineDiff::getCollectedAt));

        int recentViolations = 0;
        Map<String, Object> latest = new LinkedHashMap<>();
        for (BaselineDiff diff : recent) {
            int total = diff.getTotalDiff() == null ? 0 : diff.getTotalDiff();
            recentViolations += total;
            if (diff.getType() != null) {
                details.putIfAbsent(diff.getType(), 0);
            }
            if (diff.getType() != null && !latest.containsKey(diff.getType())) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("totalDiff", total);
                item.put("added", diff.getAddedCount());
                item.put("removed", diff.getRemovedCount());
                item.put("modified", diff.getModifiedCount());
                item.put("collectedAt", diff.getCollectedAt() == null ? null : diff.getCollectedAt().toString());
                latest.put(diff.getType(), item);
                details.put(diff.getType(), total);
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("activeBaselines", baselines.size());
        resp.put("recentViolations", recentViolations);
        resp.put("details", details);
        resp.put("latest", latest);
        resp.put("windowDays", 7);
        return resp;
    }

    private Baseline getOrCreateBaseline(String agentId, String type) {
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type));
        if (baseline == null) {
            baseline = new Baseline();
            baseline.setAgentId(agentId);
            baseline.setType(type);
            baseline.setVersion(1);
            baseline.setStatus("PENDING_REVIEW");
            baselineMapper.insert(baseline);
        } else {
            baseline.setVersion(baseline.getVersion() + 1);
        }
        return baseline;
    }

    /**
     * S-BL-005: 复制基线
     */
    @Transactional
    public Baseline copyBaseline(String sourceAgentId, String targetAgentId, String type) {
        Baseline source = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, sourceAgentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "ACTIVE"));
        if (source == null)
            throw new BusinessException("源Agent未找到生效的" + type + "基线");

        Baseline target = getOrCreateBaseline(targetAgentId, type);
        target.setStatus("PENDING_REVIEW"); // 复制过来默认待审核
        baselineMapper.updateById(target);

        // 清除目标旧项
        baselineItemMapper.delete(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, target.getId()));

        // 复制项
        List<BaselineItem> sourceItems = baselineItemMapper.selectList(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, source.getId()));
        for (BaselineItem item : sourceItems) {
            BaselineItem newItem = new BaselineItem();
            newItem.setBaselineId(target.getId());
            newItem.setItemKey(item.getItemKey());
            newItem.setItemData(item.getItemData());
            baselineItemMapper.insert(newItem);
        }
        return target;
    }

    /**
     * S-BL-006: 手动添加基线项
     */
    @Transactional
    public void addManualItem(String agentId, String type, Map<String, Object> itemData) {
        Baseline baseline = getOrCreateBaseline(agentId, type);

        BaselineItem bi = new BaselineItem();
        bi.setBaselineId(baseline.getId());
        bi.setItemKey(buildItemKey(type, itemData));
        try {
            bi.setItemData(objectMapper.writeValueAsString(itemData));
        } catch (Exception e) {
            throw new BusinessException("序列化失败");
        }

        // 如果key已存在则更新，不存在则插入
        BaselineItem existing = baselineItemMapper.selectOne(
                new LambdaQueryWrapper<BaselineItem>()
                        .eq(BaselineItem::getBaselineId, baseline.getId())
                        .eq(BaselineItem::getItemKey, bi.getItemKey()));

        if (existing != null) {
            bi.setId(existing.getId());
            baselineItemMapper.updateById(bi);
        } else {
            baselineItemMapper.insert(bi);
        }
    }

    /** 根据基线类型构造比对键 (增强画像能力) */
    private String buildItemKey(String type, Map<String, Object> item) {
        return switch (type) {
            case "PROCESS" -> {
                String name = String.valueOf(item.getOrDefault("name", ""));
                String path = String.valueOf(item.getOrDefault("path", ""));
                yield name + "|" + path;
            }
            case "PORT" -> {
                // 端口身份由「端口 + 协议」决定；进程名变化应体现为 modified 而不是新增+缺失
                String port = String.valueOf(item.getOrDefault("port", ""));
                String proto = String.valueOf(item.getOrDefault("protocol", ""));
                yield port + "|" + proto;
            }
            case "USB" -> String.valueOf(item.getOrDefault("serialNumber", ""));
            case "LOGIN" -> item.getOrDefault("username", "") + "|" + item.getOrDefault("loginType", "");
            case "SOFTWARE" -> item.getOrDefault("name", "") + "|" + item.getOrDefault("publisher", "");
            default -> String.valueOf(item.hashCode());
        };
    }
}
