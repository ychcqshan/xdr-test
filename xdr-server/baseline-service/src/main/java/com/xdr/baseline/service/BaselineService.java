package com.xdr.baseline.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.baseline.client.ThreatServiceClient;
import com.xdr.baseline.mapper.BaselineDiffMapper;
import com.xdr.baseline.mapper.BaselineItemMapper;
import com.xdr.baseline.mapper.BaselineMapper;
import com.xdr.baseline.mapper.BaselineSampleMapper;
import com.xdr.baseline.model.Baseline;
import com.xdr.baseline.model.BaselineDiff;
import com.xdr.baseline.model.BaselineItem;
import com.xdr.baseline.model.BaselineSample;
import com.xdr.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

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
    private final BaselineSampleMapper baselineSampleMapper;
    private final ObjectMapper objectMapper;
    private final com.xdr.baseline.client.AssetServiceClient assetServiceClient;
    private final ThreatServiceClient threatServiceClient;
    private final com.xdr.common.datascope.AssetOwnershipGuard ownership;

    private static final double FREQUENCY_THRESHOLD = 0.5; // 50% occurrence threshold

    /** 默认学习时长：一天。原来固定 168 小时，等于要求用户等一周，实际没人等 */
    private static final int DEFAULT_LEARNING_HOURS = 24;

    /** 相同偏差的告警冷却时间，避免持续偏差每轮都生成告警 */
    private static final long ALERT_COOLDOWN_MINUTES = 30;

    /**
     * S-BL-001/002/003: 启动基线学习
     *
     * 学习不再"从资产历史反推"，而是边收边学：学习期内 Agent 每上报一轮快照，
     * 就把其中每个项在 baseline_sample 里累加一次；到期或手动完结时按出现频率成稿。
     *
     * 同一 agent+type 只有一行（唯一索引），所以重复发起学习是"刷新"，不是新增一条：
     * 复用原记录、清空上次样本、重置轮次，版本号留到成稿时再 +1。
     */
    public Baseline startLearning(String agentId, String type, int durationHours) {
        // 写操作更要挡：基线学习会给目标终端落一套"标准形态"，
        // 越权发起等于替别的单位决定了什么算异常，后续所有偏差与告警都建立在它上面。
        ownership.assertVisible(agentId, "基线");
        int hours = durationHours <= 0 ? DEFAULT_LEARNING_HOURS : durationHours;

        Baseline existing = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type));
        if (existing != null && "LEARNING".equals(existing.getStatus())) {
            throw new BusinessException("该Agent的" + type + "基线正在学习中");
        }

        if (existing == null) {
            existing = new Baseline();
            existing.setAgentId(agentId);
            existing.setType(type);
            existing.setVersion(1);
            existing.setStatus("LEARNING");
            existing.setLearningStart(LocalDateTime.now());
            existing.setLearningEnd(LocalDateTime.now().plusHours(hours));
            existing.setLearningDurationHours(hours);
            existing.setSampleRounds(0);
            baselineMapper.insert(existing);
            return existing;
        }

        // 刷新学习：保留已有的基线项，成稿时才替换，避免学习期内这台机器完全失去标准
        existing.setStatus("LEARNING");
        existing.setLearningStart(LocalDateTime.now());
        existing.setLearningEnd(LocalDateTime.now().plusHours(hours));
        existing.setLearningDurationHours(hours);
        existing.setSampleRounds(0);
        baselineMapper.updateById(existing);
        clearSamples(existing.getId());
        log.info("基线重新学习: agent={} type={} 时长={}h", agentId, type, hours);
        return existing;
    }

    /** 物理清空某条基线积累的采样项（重新学习或成稿后调用，逻辑删除会撞唯一键） */
    private void clearSamples(String baselineId) {
        baselineSampleMapper.purgeByBaseline(baselineId);
    }

    /** 学习期内累积一轮快照样本 */
    @Transactional
    public Map<String, Object> accumulate(String agentId, String type, Baseline learning,
                                          List<Map<String, Object>> items) {
        int rounds = (learning.getSampleRounds() == null ? 0 : learning.getSampleRounds()) + 1;

        // 一次查出该基线已有样本，避免 480 个进程逐条查库
        Map<String, BaselineSample> existing = baselineSampleMapper.selectList(
                        new LambdaQueryWrapper<BaselineSample>()
                                .eq(BaselineSample::getBaselineId, learning.getId()))
                .stream()
                .collect(Collectors.toMap(BaselineSample::getItemHash, s -> s, (a, b) -> a));

        LocalDateTime now = LocalDateTime.now();
        int fresh = 0;
        for (Map<String, Object> item : items) {
            String key = buildItemKey(type, item);
            String hash = md5(key);
            BaselineSample sample = existing.get(hash);
            try {
                if (sample == null) {
                    sample = new BaselineSample();
                    sample.setBaselineId(learning.getId());
                    sample.setItemKey(key);
                    sample.setItemHash(hash);
                    sample.setItemData(objectMapper.writeValueAsString(item));
                    sample.setSeenCount(1);
                    sample.setFirstSeen(now);
                    sample.setLastSeen(now);
                    baselineSampleMapper.insert(sample);
                    fresh++;
                } else {
                    sample.setSeenCount((sample.getSeenCount() == null ? 0 : sample.getSeenCount()) + 1);
                    sample.setLastSeen(now);
                    sample.setItemData(objectMapper.writeValueAsString(item));
                    baselineSampleMapper.updateById(sample);
                }
            } catch (Exception e) {
                log.warn("采样项写入失败: agent={} type={} key={}", agentId, type, key);
            }
        }

        learning.setSampleRounds(rounds);
        baselineMapper.updateById(learning);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "LEARNING");
        resp.put("rounds", rounds);
        resp.put("sampled", items.size());
        resp.put("newItems", fresh);
        resp.put("totalDiff", 0);
        return resp;
    }

    /**
     * 完结学习：按出现频率成稿。
     *
     * 规则简单到能解释清楚：
     * - 出现轮次 / 总轮次 >= 50% 才算"这机器的常态"；
     * - 只有一轮采样时全部纳入（第一轮看见的就是当时的现状）；
     * - 一条都收不到就明确告诉调用方原因，不再返回 200 + 什么也不做。
     *
     * 原来有基线项（说明这条基线此前生效过）则学完直接生效并升版本；
     * 首次学习则转 PENDING_REVIEW 等人工审查。
     */
    @Transactional
    public Map<String, Object> finishLearning(String agentId, String type) {
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "LEARNING"));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("type", type);

        if (baseline == null) {
            resp.put("finished", false);
            resp.put("reason", "没有处于学习中的基线");
            return resp;
        }

        int rounds = baseline.getSampleRounds() == null ? 0 : baseline.getSampleRounds();
        resp.put("rounds", rounds);

        boolean hadItems = baselineItemMapper.selectCount(new LambdaQueryWrapper<BaselineItem>()
                .eq(BaselineItem::getBaselineId, baseline.getId())) > 0;

        if (rounds == 0) {
            abortLearning(baseline, hadItems);
            resp.put("finished", false);
            resp.put("reason", "学习期内没有收到任何快照。确认探针在线，且这台终端已加载该基线类型");
            resp.put("status", baseline.getStatus());
            return resp;
        }

        List<BaselineSample> samples = baselineSampleMapper.selectList(
                new LambdaQueryWrapper<BaselineSample>().eq(BaselineSample::getBaselineId, baseline.getId()));

        List<Map<String, Object>> kept = new ArrayList<>();
        for (BaselineSample sample : samples) {
            int seen = sample.getSeenCount() == null ? 0 : sample.getSeenCount();
            double frequency = (double) seen / rounds;
            if (rounds == 1 || frequency >= FREQUENCY_THRESHOLD) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = objectMapper.readValue(sample.getItemData(), Map.class);
                    kept.add(data);
                } catch (Exception e) {
                    log.warn("采样数据解析失败，跳过: {}", sample.getItemKey());
                }
            }
        }

        resp.put("sampled", samples.size());
        if (kept.isEmpty()) {
            abortLearning(baseline, hadItems);
            resp.put("finished", false);
            resp.put("reason", "采样 " + rounds + " 轮、共 " + samples.size() + " 个项，没有一项出现率达到 50%");
            resp.put("status", baseline.getStatus());
            return resp;
        }

        saveItems(baseline.getId(), type, kept);
        clearSamples(baseline.getId());

        baseline.setStatus(hadItems ? "ACTIVE" : "PENDING_REVIEW");
        baseline.setVersion((baseline.getVersion() == null ? 1 : baseline.getVersion())
                + (hadItems ? 1 : 0));
        baseline.setLearningEnd(LocalDateTime.now());
        // 采样轮次只在学习期内有意义，成稿后归零，免得 ACTIVE 的基线还挂着「已采 N 轮」
        baseline.setSampleRounds(0);
        baselineMapper.updateById(baseline);

        resp.put("finished", true);
        resp.put("kept", kept.size());
        resp.put("status", baseline.getStatus());
        log.info("基线学习完结: agent={} type={} 轮次={} 采样={} 成稿={} 状态={}",
                agentId, type, rounds, samples.size(), kept.size(), baseline.getStatus());
        return resp;
    }

    /**
     * 学习没成稿时退出学习态。
     *
     * 原先失败分支直接 return，状态留在 LEARNING，于是这条基线永久卡死：
     * 再点「开始学习」会被"正在学习中"挡住，用户没有任何自救手段。
     * 之前有基线项（说明本来生效过）就恢复 ACTIVE，否则置 INACTIVE 等重新学习。
     */
    private void abortLearning(Baseline baseline, boolean hadItems) {
        baseline.setStatus(hadItems ? "ACTIVE" : "INACTIVE");
        baseline.setLearningEnd(LocalDateTime.now());
        baseline.setSampleRounds(0);
        baselineMapper.updateById(baseline);
        clearSamples(baseline.getId());
    }

    /**
     * S-BL-004: 导入当前系统快照为基线
     */
    @Transactional
    public Baseline importBaseline(String agentId, String type, List<Map<String, Object>> items) {
        ownership.assertVisible(agentId, "基线");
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
        List<Baseline> list = loadScoped(type, unitLevel1, unitLevel2, unitLevel3, unitLevel4, responsiblePerson);
        list.forEach(this::fillScope);
        return list;
    }

    /** 分页版基线列表：列表页使用，避免一次加载全部基线 */
    public com.xdr.common.dto.PageResponse<Baseline> listBaselinesPage(String type, String unitLevel1,
            String unitLevel2, String unitLevel3, String unitLevel4, String responsiblePerson,
            int page, int size) {
        return listBaselinesPage(type, unitLevel1, unitLevel2, unitLevel3, unitLevel4,
                responsiblePerson, null, null, null, null, null, page, size);
    }

    /** 分页版基线列表（含终端 / 状态 / 时间范围 / 跨级单位模糊） */
    public com.xdr.common.dto.PageResponse<Baseline> listBaselinesPage(String type, String unitLevel1,
            String unitLevel2, String unitLevel3, String unitLevel4, String responsiblePerson,
            String agentId, String status, LocalDateTime startTime, LocalDateTime endTime,
            String unit, int page, int size) {
        List<Baseline> all = loadScoped(type, unitLevel1, unitLevel2, unitLevel3, unitLevel4,
                responsiblePerson, agentId, status, startTime, endTime, unit);
        int pageSize = Math.min(size, 200);
        int pageNo = Math.max(page, 1);
        int from = Math.min((pageNo - 1) * pageSize, all.size());
        int to = Math.min(from + pageSize, all.size());
        List<Baseline> records = new ArrayList<>(all.subList(from, to));
        records.forEach(this::fillScope);
        return com.xdr.common.dto.PageResponse.of(records, all.size(), pageNo, pageSize);
    }

    /**
     * 列表取数 + 组织裁剪。
     *
     * <h3>为什么裁剪放在内存里，而不是拼 SQL</h3>
     * 其他服务的裁剪能下推成 {@code unit_level1 = ?}，是因为它们的表上真有单位列。
     * 本服务的 {@code baseline} 表虽然有 unit_level1..4 四列，但**全项目没有一处写入**，
     * 恒为 NULL——这正是原来"按所属单位筛选"永远返回空的原因。
     * 既然 SQL 里没有可比的列，就只能先取候选集、再按终端归属逐条判定。
     *
     * <h3>为什么可以接受全量取回</h3>
     * 基线是"终端 × 类型"粒度：一台终端最多 5 条（进程/端口/登录/外设/软件），
     * 千台终端也只有几千行，且每行不含大字段（明细在 baseline_item）。
     * 相比把归属冗余到 baseline 表并要求迁移历史数据，这里选择了不改表结构的做法。
     *
     * 单位与责任人筛选同样改成对**已解析的归属**生效，因此顺手修好了原先恒空的筛选项。
     */
    private List<Baseline> loadScoped(String type, String unitLevel1, String unitLevel2,
            String unitLevel3, String unitLevel4, String responsiblePerson) {
        return loadScoped(type, unitLevel1, unitLevel2, unitLevel3, unitLevel4,
                responsiblePerson, null, null, null, null, null);
    }

    /**
     * 列表取数 + 组织裁剪（扩展版）。
     *
     * 在原有「类型 + 四级单位 + 责任人」之上补三类常用条件：
     * agentId（按终端定位）、status（合规状态）、时间范围（最后快照时间）。
     * 这些正是列表上已经展示的要素——列表能看到的列，查询条件就该能筛，
     * 否则用户只能靠肉眼在分页里翻。
     *
     * @param unit 跨级模糊：运维只记得"华北"时不必关心它落在第几级。
     *             与四级精确条件是**叠加**关系（先精确收窄，再模糊过滤），不是替代。
     */
    private List<Baseline> loadScoped(String type, String unitLevel1, String unitLevel2,
            String unitLevel3, String unitLevel4, String responsiblePerson,
            String agentId, String status, LocalDateTime startTime, LocalDateTime endTime,
            String unit) {
        LambdaQueryWrapper<Baseline> query = new LambdaQueryWrapper<>();
        if (type != null && !type.isEmpty() && !"ALL".equals(type)) {
            query.eq(Baseline::getType, type);
        }
        // 终端与状态是 baseline 表上真有的列，可以下推成 SQL，不必进内存筛
        if (StringUtils.hasText(agentId)) {
            String kw = agentId.trim();
            query.like(Baseline::getAgentId, kw);
        }
        if (StringUtils.hasText(status)) {
            query.eq(Baseline::getStatus, status.trim());
        }
        // 时间范围：倒挂时静默交换，避免用户选反了得到空结果却不知道原因
        LocalDateTime st = startTime;
        LocalDateTime et = endTime;
        if (st != null && et != null && st.isAfter(et)) {
            LocalDateTime t = st;
            st = et;
            et = t;
        }
        if (st != null) {
            query.ge(Baseline::getLearningEnd, st);
        }
        if (et != null) {
            query.le(Baseline::getLearningEnd, et);
        }
        query.orderByDesc(Baseline::getLearningEnd);
        List<Baseline> candidates = baselineMapper.selectList(query);

        boolean needOwner = StringUtils.hasText(unitLevel1) || StringUtils.hasText(unitLevel2)
                || StringUtils.hasText(unitLevel3) || StringUtils.hasText(unitLevel4)
                || StringUtils.hasText(responsiblePerson) || StringUtils.hasText(unit);
        com.xdr.common.datascope.DataScope scope = com.xdr.common.datascope.DataScope.current();

        // 归属必须**始终**解析，不能因为"当前用户不受限"就跳过：
        // 它的作用不只是裁剪，还要回填「所属单位/责任人」两列——
        // 表里这两列恒为 NULL，跳过解析就等于让管理员看到空列，
        // 那正是本次要修的问题。代价是每页 N 次跨服务查询，由 5 分钟缓存摊薄。
        // （单终端接口 active/{agentId} 不受影响：它在 guard 里走的是不受限即返回的快速路径。）
        List<Baseline> result = new ArrayList<>(candidates.size());
        for (Baseline b : candidates) {
            com.xdr.common.datascope.AssetOwnershipGuard.Owner owner = ownership.ownerOf(b.getAgentId());
            if (!ownership.visible(b.getAgentId(), scope, owner)) {
                continue;
            }
            if (needOwner && !matchesOwner(owner, unitLevel1, unitLevel2, unitLevel3, unitLevel4,
                    responsiblePerson)) {
                continue;
            }
            // 跨级模糊：在已解析的归属上判断，因此对"表里没有单位列"的基线同样有效
            if (StringUtils.hasText(unit) && !containsUnit(owner, unit.trim())) {
                continue;
            }
            // 把归属回填到返回值上：表里这几列恒为 NULL，不回填前端就看不到所属单位与责任人
            if (owner != null) {
                b.setUnitLevel1(owner.unit1());
                b.setUnitLevel2(owner.unit2());
                b.setUnitLevel3(owner.unit3());
                b.setUnitLevel4(owner.unit4());
                if (!StringUtils.hasText(b.getResponsiblePerson())) {
                    b.setResponsiblePerson(owner.responsiblePerson());
                }
            }
            result.add(b);
        }
        return result;
    }

    /** 跨级模糊：四级单位任一包含关键词即命中；归属未登记时视为不匹配 */
    private boolean containsUnit(com.xdr.common.datascope.AssetOwnershipGuard.Owner owner, String kw) {
        if (owner == null) {
            return false;
        }
        for (String u : new String[] { owner.unit1(), owner.unit2(), owner.unit3(), owner.unit4() }) {
            if (u != null && u.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /** 单位/责任人筛选：只对传了值的层级生效，未登记归属的条目在筛选时视为不匹配 */
    private boolean matchesOwner(com.xdr.common.datascope.AssetOwnershipGuard.Owner owner,
            String unitLevel1, String unitLevel2, String unitLevel3, String unitLevel4,
            String responsiblePerson) {
        if (owner == null) {
            return false;
        }
        if (StringUtils.hasText(unitLevel1) && !unitLevel1.equals(owner.unit1())) {
            return false;
        }
        if (StringUtils.hasText(unitLevel2) && !unitLevel2.equals(owner.unit2())) {
            return false;
        }
        if (StringUtils.hasText(unitLevel3) && !unitLevel3.equals(owner.unit3())) {
            return false;
        }
        if (StringUtils.hasText(unitLevel4) && !unitLevel4.equals(owner.unit4())) {
            return false;
        }
        if (StringUtils.hasText(responsiblePerson)
                && !responsiblePerson.equals(owner.responsiblePerson())) {
            return false;
        }
        return true;
    }

    private void saveItems(String baselineId, String type, List<Map<String, Object>> items) {
        // 清除旧的基线项（物理删，逻辑删会让每次成稿都留下一批 deleted=1 的旧行）
        baselineItemMapper.purgeByBaseline(baselineId);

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
     * S-BL-009: 完结学习并生成基线（原「时序频率分析学习」）
     *
     * 旧实现从 asset-service 的历史记录反推：把 host_asset_record 按 last_updated 分组当快照。
     * 但那是每个指纹一条的幂等表，last_updated 只是"最后一次出现时间"，
     * 同一进程只能落在一个时间戳里，出现次数恒为 1，频率 = 1/组数，
     * 永远低于 50% 阈值 —— 实测 1027 条真实进程记录只产出 2 条。
     *
     * 现在改为消费 baseline_sample（学习期每轮快照累积出来的样本），
     * 频率 = seen_count / sample_rounds，语义与"这机器多久出现一次"一致。
     */
    @Transactional
    public Map<String, Object> learnFromHistory(String agentId, String type) {
        return finishLearning(agentId, type);
    }

    /**
     * S-BL-008: 基线比对并触发告警（管理端手动触发）
     */
    @Transactional
    public Map<String, Object> compare(String agentId, String type, List<Map<String, Object>> currentData) {
        ownership.assertVisible(agentId, "基线");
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
        // 学习中的基线先累积样本，不做比对：这一阶段的目的就是把"常态"收进来，
        // 拿还没成稿的标准去判偏差，只会把整台机器的进程都报成新增。
        Baseline learning = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "LEARNING")
                        .last("LIMIT 1"));
        if (learning != null) {
            return accumulate(agentId, type, learning, currentData);
        }

        Baseline baseline = findActiveBaseline(agentId, type);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("type", type);

        if (baseline == null) {
            resp.put("status", "NO_BASELINE");
            resp.put("totalDiff", 0);
            return resp;
        }

        // 命中的是全网模板时，先给这台终端落一条本地基线：页面能看到它，后续比对也不必重复走模板
        if (GLOBAL_AGENT.equals(baseline.getAgentId())) {
            baseline = materializeFromTemplate(baseline, agentId);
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

    /** 学习进度：页面显示「已采样 N 轮 / 还有多久到期」，避免学习中状态是个黑盒 */
    public Map<String, Object> getLearningProgress(String agentId, String type) {
        ownership.assertVisible(agentId, "基线");
        Baseline baseline = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "LEARNING")
                        .last("LIMIT 1"));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("type", type);
        if (baseline == null) {
            resp.put("learning", false);
            return resp;
        }

        Long sampled = baselineSampleMapper.selectCount(
                new LambdaQueryWrapper<BaselineSample>().eq(BaselineSample::getBaselineId, baseline.getId()));

        resp.put("learning", true);
        resp.put("baselineId", baseline.getId());
        resp.put("rounds", baseline.getSampleRounds() == null ? 0 : baseline.getSampleRounds());
        resp.put("sampled", sampled == null ? 0 : sampled);
        resp.put("learningStart", baseline.getLearningStart() == null ? null : baseline.getLearningStart().toString());
        resp.put("learningEnd", baseline.getLearningEnd() == null ? null : baseline.getLearningEnd().toString());
        return resp;
    }

    /**
     * 当前需要上报快照的基线类型清单。
     *
     * LEARNING 也要下发：边收边学依赖 Agent 在学习期持续上报快照，
     * 只返回 ACTIVE 的话，新发起的基线永远收不到样本，学到最后还是 0 条。
     */
    public Map<String, Object> getActiveTypes(String agentId) {
        // 该接口由探针以自己的 AGENT 令牌调用，网关注入的是 X-Agent-Id 而非 X-User-*，
        // 因此 DataScope 为 unrestricted、这里恒为放行——加这一句是防御性的一致收口，
        // 避免将来被前端复用而成为越权入口。
        ownership.assertVisible(agentId, "基线");
        List<Baseline> baselines = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .in(Baseline::getStatus, "ACTIVE", "LEARNING"));

        Map<String, Object> types = new LinkedHashMap<>();
        for (Baseline b : baselines) {
            Long itemCount = baselineItemMapper.selectCount(
                    new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, b.getId()));
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("version", b.getVersion() == null ? 1 : b.getVersion());
            meta.put("itemCount", itemCount == null ? 0 : itemCount);
            meta.put("baselineId", b.getId());
            meta.put("scope", "LOCAL");
            meta.put("status", b.getStatus());
            if ("LEARNING".equals(b.getStatus())) {
                meta.put("sampleRounds", b.getSampleRounds() == null ? 0 : b.getSampleRounds());
                meta.put("learningEnd", b.getLearningEnd() == null ? null : b.getLearningEnd().toString());
            }
            types.put(b.getType(), meta);
        }

        // 全网模板也要下发：终端据此知道"这些类型该上报快照了"，
        // 否则模板建好了终端不来数据，还是 0 条基线。
        List<Baseline> templates = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, GLOBAL_AGENT)
                        .eq(Baseline::getStatus, "ACTIVE"));
        for (Baseline t : templates) {
            if (types.containsKey(t.getType())) {
                continue;
            }
            Long itemCount = baselineItemMapper.selectCount(
                    new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, t.getId()));
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("version", t.getVersion() == null ? 1 : t.getVersion());
            meta.put("itemCount", itemCount == null ? 0 : itemCount);
            meta.put("baselineId", t.getId());
            meta.put("scope", "GLOBAL");
            types.put(t.getType(), meta);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("agentId", agentId);
        resp.put("types", types);
        return resp;
    }

    /** 最近的比对记录（供偏差趋势 / Visual Diff 使用） */
    public List<BaselineDiff> listDiffs(String agentId, String type, int limit) {
        ownership.assertVisible(agentId, "基线");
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
        Baseline baseline = findActiveBaseline(agentId, type);
        if (baseline == null) {
            throw new BusinessException("未找到生效的" + type + "基线");
        }
        return baseline;
    }

    /**
     * 取某台终端某类型生效中的基线：本地优先，没有本地则回退全局模板。
     *
     * 有了这条回退，"全网基线"才成立 —— 否则 500 台终端要一台台点"开始学习"，
     * 等 7 天再一台台审批，实际结果就是一条基线都没有（线上现状）。
     */
    private Baseline findActiveBaseline(String agentId, String type) {
        Baseline local = baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "ACTIVE")
                        .orderByDesc(Baseline::getVersion)
                        .last("LIMIT 1"));
        if (local != null) {
            return local;
        }
        return baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, GLOBAL_AGENT)
                        .eq(Baseline::getType, type)
                        .eq(Baseline::getStatus, "ACTIVE")
                        .orderByDesc(Baseline::getVersion)
                        .last("LIMIT 1"));
    }

    /** 模板命中后给这台终端落一条本地基线，让基线页能看见、后续比对不必再走模板 */
    private Baseline materializeFromTemplate(Baseline template, String agentId) {
        synchronized (this) {
            Baseline again = baselineMapper.selectOne(
                    new LambdaQueryWrapper<Baseline>()
                            .eq(Baseline::getAgentId, agentId)
                            .eq(Baseline::getType, template.getType())
                            .eq(Baseline::getStatus, "ACTIVE")
                            .last("LIMIT 1"));
            if (again != null) {
                return again;
            }
            Baseline local = new Baseline();
            local.setAgentId(agentId);
            local.setType(template.getType());
            local.setStatus("ACTIVE");
            local.setVersion(template.getVersion() == null ? 1 : template.getVersion());
            local.setLearningStart(LocalDateTime.now());
            local.setLearningEnd(LocalDateTime.now());
            local.setLearningDurationHours(template.getLearningDurationHours());
            local.setUnitLevel1(template.getUnitLevel1());
            local.setUnitLevel2(template.getUnitLevel2());
            local.setUnitLevel3(template.getUnitLevel3());
            local.setUnitLevel4(template.getUnitLevel4());
            local.setResponsiblePerson(template.getResponsiblePerson());
            baselineMapper.insert(local);
            copyItems(template.getId(), local.getId());
            log.info("终端 {} 按模板建立 {} 基线（模板 {}）", agentId, template.getType(), template.getId());
            return local;
        }
    }

    private void copyItems(String fromBaselineId, String toBaselineId) {
        List<BaselineItem> items = baselineItemMapper.selectList(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, fromBaselineId));
        for (BaselineItem item : items) {
            BaselineItem copy = new BaselineItem();
            copy.setBaselineId(toBaselineId);
            copy.setItemKey(item.getItemKey());
            copy.setItemData(item.getItemData());
            baselineItemMapper.insert(copy);
        }
    }

    /** 把某条已生效基线提升为全网模板（同类型只保留一条模板） */
    @Transactional
    public Baseline promoteToTemplate(String baselineId) {
        Baseline src = baselineMapper.selectById(baselineId);
        if (src == null) {
            throw new BusinessException("基线不存在");
        }
        // 提升为模板会影响网内所有终端：别的单位的标准一旦被设成模板，
        // 全网没建本地基线的机器都会按它比对，偏差与告警随之按别人的口径产生。
        // 这是本模块影响面最大的写操作，必须在写入前挡掉跨单位调用。
        ownership.assertVisible(src.getAgentId(), "基线");
        if (!"ACTIVE".equals(src.getStatus())) {
            throw new BusinessException("只有 ACTIVE 状态的基线可以设为模板，当前为 " + src.getStatus());
        }
        if (GLOBAL_AGENT.equals(src.getAgentId())) {
            return src;
        }
        removeTemplate(src.getType());

        Baseline template = new Baseline();
        template.setAgentId(GLOBAL_AGENT);
        template.setType(src.getType());
        template.setStatus("ACTIVE");
        template.setVersion(src.getVersion() == null ? 1 : src.getVersion());
        template.setLearningStart(src.getLearningStart());
        template.setLearningEnd(src.getLearningEnd());
        template.setLearningDurationHours(src.getLearningDurationHours());
        template.setUnitLevel1(src.getUnitLevel1());
        template.setUnitLevel2(src.getUnitLevel2());
        template.setUnitLevel3(src.getUnitLevel3());
        template.setUnitLevel4(src.getUnitLevel4());
        template.setResponsiblePerson(src.getResponsiblePerson());
        baselineMapper.insert(template);
        copyItems(src.getId(), template.getId());
        log.info("基线 {} 已提升为 {} 全局模板", baselineId, src.getType());
        template.setScope("GLOBAL");
        return template;
    }

    /** 删除某类型的全局模板，终端已落地的本地基线不受影响 */
    @Transactional
    public void removeTemplate(String type) {
        List<Baseline> templates = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, GLOBAL_AGENT)
                        .eq(Baseline::getType, type));
        for (Baseline template : templates) {
            baselineItemMapper.purgeByBaseline(template.getId());
            baselineMapper.deleteById(template.getId());
        }
    }

    /** 当前全网模板列表 */
    public List<Baseline> listTemplates() {
        List<Baseline> templates = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, GLOBAL_AGENT)
                        .orderByAsc(Baseline::getType));
        templates.forEach(b -> b.setScope("GLOBAL"));
        return templates;
    }

    /** 列表返回前补 scope，前端据此区分"这台机器的基线"与"全网模板" */
    private void fillScope(Baseline baseline) {
        if (baseline == null) {
            return;
        }
        baseline.setScope(GLOBAL_AGENT.equals(baseline.getAgentId()) ? "GLOBAL" : "LOCAL");
    }

    /**
     * 「修改」判定不参与的字段：这些值每轮快照都会变，拿它们比等于每台机器每轮都报大量偏差。
     *
     * 典型是被 pid 拖死的 PROCESS：进程重启、PID 重排后同一条基线项看起来"变了"，
     * 于是偏差数恒等于进程数，趋势图是一条高位横线，报表完全不可读。
     * 这里按类型列出不稳定字段，比对前先剔掉，只比"这条基线该项应该长什么样"的稳定部分。
     */
    private static final Map<String, Set<String>> VOLATILE_FIELDS = Map.of(
            "PROCESS", Set.of("pid", "cpuPercent", "memoryPercent", "username", "startTime", "createTime"),
            "PORT", Set.of("pid", "processName", "state", "lastSeen", "timestamp"),
            "LOGIN", Set.of("loginTime", "logonId", "sessionId", "timestamp"),
            "USB", Set.of("lastSeen", "mountPoint", "timestamp"),
            "SOFTWARE", Set.of("installDate", "lastUsed", "timestamp"));

    /** 全局模板基线用的保留 agentId。真实终端 ID 都是 AGENT-xxx，不会撞。 */
    public static final String GLOBAL_AGENT = "__GLOBAL__";

    /** 去掉不稳定字段后的视图，用于「修改」判定 */
    private Map<String, Object> stableView(String type, Map<String, Object> data) {
        Set<String> volatileFields = VOLATILE_FIELDS.get(type);
        if (volatileFields == null || volatileFields.isEmpty() || data == null) {
            return data;
        }
        Map<String, Object> view = new HashMap<>(data);
        view.keySet().removeAll(volatileFields);
        return view;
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
                    // 只比稳定字段：pid、登录时间这类每轮必变的值不参与「修改」判定
                    if (!stableView(type, baselineData).equals(stableView(type, currentVal))) {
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
        ownership.assertVisible(agentId, "基线");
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
        ownership.assertVisible(agentId, "基线");
        return baselineMapper.selectOne(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getAgentId, agentId)
                        .eq(Baseline::getType, type)
                        .orderByDesc(Baseline::getVersion)
                        .last("LIMIT 1"));
    }

    /** 查询基线项列表 */
    public List<BaselineItem> getBaselineItems(String baselineId) {
        // 入参是 baselineId 而不是 agentId，但一样能越权：基线项里是整台机器的
        // 进程、端口、外设、登录与软件清单，泄露粒度与资产详情等同。
        // 先取基线拿到 agentId 再判归属，两步之间不存在可绕过路径。
        Baseline baseline = baselineMapper.selectById(baselineId);
        if (baseline == null) {
            throw new BusinessException("基线不存在");
        }
        ownership.assertVisible(baseline.getAgentId(), "基线");
        return baselineItemMapper.selectList(
                new LambdaQueryWrapper<BaselineItem>().eq(BaselineItem::getBaselineId, baselineId));
    }

    /**
     * S-BL-011: 基线统计（真实数据）
     * 汇总 ACTIVE 基线数量、最近 7 天偏差总量、各类型最近一次偏差。
     */
    public Map<String, Object> getBaselineStats(String agentId) {
        ownership.assertVisible(agentId, "基线");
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
        // 两端都要校验：读源端是"看一眼别人的机器"，写目标端是"用别人的标准覆盖本机"，
        // 两者都是越权。只校验一端等于把另一半洞留着。
        ownership.assertVisible(sourceAgentId, "基线");
        ownership.assertVisible(targetAgentId, "基线");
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
        baselineItemMapper.purgeByBaseline(target.getId());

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
        ownership.assertVisible(agentId, "基线");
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

    /** item_key 可能包含很长的程序路径，用 md5 做唯一键避免超索引长度 */
    private String md5(String text) {
        return org.springframework.util.DigestUtils.md5DigestAsHex(
                text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
