package com.xdr.threat.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xdr.common.datascope.DataScope;
import com.xdr.common.datascope.DataScopeHeaders;
import com.xdr.threat.model.Alert;
import com.xdr.threat.model.Detection;
import com.xdr.threat.mapper.AlertMapper;
import com.xdr.threat.mapper.DetectionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通知中心。
 *
 * <h3>为什么通知不建新表</h3>
 * 通知不是独立实体，它是「需要人来处置的事」的一个**视图**：
 * 未处置的高危告警、未研判的检测发现。这几类数据本身已经在 alert / detection 表里，
 * 再建一张 notification 表意味着：写告警时要同步写通知、改告警状态时要同步改通知状态、
 * 删告警时要级联删通知——三处双写必然有一处漏掉，最后出现「告警已处置但通知还在红点」。
 * 所以这里做**派生查询**：每次直接读源表，天然一致。
 *
 * <h3>代价与取舍</h3>
 * 派生查询无法支持「已读」状态（源表里没有这个字段）。
 * 折中：未读数只统计「需要决策的」（CRITICAL/HIGH 且未处置），
 * 用户对这个数字的心理预期本来就是"我还有几件事要处理"，而不是"有几条我没点开"。
 * 真正的"已读"语义留给后续引入独立通知表时再做——那时它才是一个有独立生命周期的实体。
 *
 * <h3>数据权限</h3>
 * 必须走 {@link DataScope}：通知中心是概览级入口，最容易出现
 * "二级单位用户看到全网高危告警"的越权。裁剪口径与告警/检测列表完全一致。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private final AlertMapper alertMapper;
    private final DetectionMapper detectionMapper;

    /** 需要人决策的告警等级：MEDIUM 及以下不进通知中心，否则红点永远是红的 */
    private static final List<String> DECISION_LEVELS = List.of("CRITICAL", "HIGH");
    /** 已处置的告警状态，不进通知 */
    private static final List<String> CLOSED_ALERT_STATUS = List.of("RESOLVED", "IGNORED");
    /** 已研判的检测发现状态，不进通知 */
    private static final List<String> CLOSED_DETECT_STATUS = List.of("CONFIRMED", "DISMISSED");

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 归并前最多扫描多少行。超过说明积压已超出"通知面板能处理"的规模，需去列表批量处置 */
    private static final int MAX_SCAN = 2000;

    /**
     * 最近的通知列表，按时间倒序。
     *
     * <h3>为什么按 (终端, 标题) 归并，而不是一条告警一条通知</h3>
     * 线上实测：228 条 HIGH 全是 NEW，其中绝大部分是同一台终端每轮采集都报的
     * 「基线偏差告警: PROCESS」。如果原样倒进通知中心，红点显示 228，
     * 用户既不会逐条点开，也不会因此更警觉——数字大到一定程度就不再传达信息，
     * 反而训练用户无视这个红点。
     *
     * 通知要回答的是「有几件事需要我处理」，而不是「库里有多少行」。
     * 所以按 (agentId, title) 归并成一条，count 表示重复次数；
     * 同一台机器的同类问题处理一次就够了，这正是通知与台账的区别。
     *
     * @param limit 最多返回多少条（默认 20，上限 100）
     */
    public Map<String, Object> recent(Integer limit) {
        int size = limit == null ? 20 : Math.max(1, Math.min(limit, 100));
        DataScope scope = DataScope.current();
        LocalDateTime now = LocalDateTime.now();

        // 归并后的 key -> 聚合结果。用 LinkedHashMap 保持首次出现顺序，
        // 最后再按时间整体排序（保持"最新在前"的直觉）
        Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();

        // 1) 未处置的高危告警
        QueryWrapper<Alert> aq = new QueryWrapper<>();
        aq.in("level", DECISION_LEVELS);
        aq.notIn("status", CLOSED_ALERT_STATUS);
        applyScope(aq, "unit_level1", scope);
        // 归并需要看全量才能算准重复次数，所以取一个足够大的上限。
        // 不能只取 size 条：那样"3 条同类"和"300 条同类"看起来一模一样，
        // 而这恰恰是用户判断严重程度的主要依据。
        //
        // 2000 这个上限的含义：超过它就说明积压已经远超"能在通知中心处理"的规模，
        // 那时正确做法是去告警列表做批量处置，而不是继续在通知面板里翻。
        // 出现截断时下面的 truncated 标记会告诉前端，不要假装数据完整。
        aq.orderByDesc("created_at");
        aq.last("LIMIT " + MAX_SCAN);
        List<Alert> alertRows = safe(alertMapper.selectList(aq));
        boolean truncated = alertRows.size() >= MAX_SCAN;
        for (Alert a : alertRows) {
            // 归并键用 threatType + 归一化标题，而不是原始标题。
            // 原因：同一件事的标题会随细节变化——「终端入侵痕迹预警: 发现2项异常」和
            // 「…发现3项异常」其实是同一类问题被拆成了两条，用户看到 4 条相似的标题
            // 只会更困惑。标题里的数字在归并键里抹掉，但展示时保留原样。
            String key = "A|" + a.getAgentId() + "|" + nz(a.getThreatType()) + "|" + normTitle(a.getTitle());
            Map<String, Object> exist = grouped.get(key);
            if (exist == null) {
                grouped.put(key, alertToNotification(a, now, 1));
            } else {
                // 只累加计数，保留最新那条的 id/时间（列表按最新排序才有意义）
                exist.put("count", asInt(exist.get("count")) + 1);
            }
        }

        // 2) 未研判的检测发现，同样按 (终端, 规则名) 归并
        QueryWrapper<Detection> dq = new QueryWrapper<>();
        dq.in("severity", DECISION_LEVELS);
        dq.notIn("status", CLOSED_DETECT_STATUS);
        applyScope(dq, "unit_level1", scope);
        dq.orderByDesc("created_at");
        dq.last("LIMIT " + MAX_SCAN);
        List<Detection> detectRows = safe(detectionMapper.selectList(dq));
        truncated = truncated || detectRows.size() >= MAX_SCAN;
        for (Detection d : detectRows) {
            String key = "D|" + d.getAgentId() + "|" + d.getRuleName();
            Map<String, Object> exist = grouped.get(key);
            if (exist == null) {
                grouped.put(key, detectionToNotification(d, now, 1));
            } else {
                exist.put("count", asInt(exist.get("count")) + 1);
            }
        }

        List<Map<String, Object>> items = new ArrayList<>(grouped.values());
        items.sort(Comparator.comparing(
                (Map<String, Object> m) -> String.valueOf(m.get("time")),
                Comparator.nullsLast(Comparator.reverseOrder())));
        int totalGroups = items.size();
        if (items.size() > size) {
            items = new ArrayList<>(items.subList(0, size));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        // 未读数 = 归并后的**事件条数**，与列表同口径。
        // 这个数必须等于"点开后能看到的条数"，否则红点的数字和列表对不上，
        // 用户会认为系统在编数字。
        out.put("unread", totalGroups);
        // 扫描被截断时如实告知：前端据此提示"积压已超出通知面板规模，请到告警列表批量处置"。
        // 不告诉的话，用户会以为这就是全部，从而漏掉更早的高危事件。
        out.put("truncated", truncated);
        out.put("scope", scopeView(scope));
        return out;
    }

    /**
     * 只取未读数，供顶栏红点轮询。
     *
     * <p>与 {@link #recent} 分开是因为调用频率完全不同：顶栏每 60 秒问一次，
     * 而它只需要一个数字。
     *
     * <p>这里统计的是**去重后的事件数**，不是告警行数——口径必须与
     * {@link #recent} 的 unread 一致，否则顶栏显示 228、点开只有 6 条，
     * 用户会以为面板漏了数据。
     *
     * <h3>为什么用 groupBy 查出来再数，而不是 selectCount</h3>
     * {@code selectCount} 配 {@code groupBy} 生成的是
     * {@code SELECT COUNT(*) ... GROUP BY ...}，返回**每组一行**，
     * 而 MyBatis-Plus 的 {@code selectCount} 只取第一条，得到的是「第一组的行数」
     * 而不是「组数」。这个错误极具欺骗性：数字看着像对的（不为 0、量级接近），
     * 直到某天只有一组时才发现它等于全部行数。
     * 用 {@code selectObjs} 拿到每组的第一列再计数，语义无歧义。
     */
    /**
     * 只取未读数，供顶栏红点轮询。
     *
     * <h3>为什么不另写一套 SQL 计数</h3>
     * 最初这里用 {@code groupBy + selectCount} 自己算，结果与 {@link #recent} 的归并
     * 口径不同（SQL 抹不掉标题里的数字），红点说 9 条、面板里 6 条。
     * 两处算同一个数字，早晚会漂移，而漂移时的表现是"红点数和列表对不上"，
     * 用户第一反应是系统在编数字。
     *
     * 所以这里直接复用 {@link #recent} 的归并结果：唯一事实来源，
     * 代价是每次轮询多拉一次明细（上限 2000 行、只取需要的列）。
     * 在 60 秒一次的频率下这个代价可以接受——正确性比省那几毫秒重要。
     */
    public Map<String, Object> unreadCount() {
        Map<String, Object> full = recent(100);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) full.get("items");

        long alerts = 0;
        long detections = 0;
        for (Map<String, Object> it : items == null ? List.<Map<String, Object>>of() : items) {
            if ("ALERT".equals(it.get("kind"))) {
                alerts++;
            } else {
                detections++;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("alertCount", alerts);
        out.put("detectionCount", detections);
        // 注意：total 只统计"归并后的事件数"，而 recent(100) 最多返回 100 条。
        // 若事件数超过 100，这里会封顶在 100 —— 前端把 >99 显示成 "99+"，
        // 所以用户不会看到"101"这种精确到个位却不可信的数字。
        out.put("total", alerts + detections);
        return out;
    }

    private Map<String, Object> alertToNotification(Alert a, LocalDateTime now, int count) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", "alert:" + a.getId());
        m.put("kind", "ALERT");
        m.put("refId", a.getId());
        m.put("level", a.getLevel());
        m.put("title", a.getTitle());
        m.put("summary", truncate(a.getDescription(), 160));
        m.put("agentId", a.getAgentId());
        m.put("time", fmt(a.getCreatedAt()));
        m.put("ago", ago(a.getCreatedAt(), now));
        // 同类事件的重复次数。前端据此显示"×12"，
        // 让用户知道这不是第一次发生——单看一条告警是看不出这个的
        m.put("count", count);
        // 去向：点了通知要能落到具体页面，否则"可回访"就是空话
        m.put("route", "/alerts?keyword=" + enc(a.getAgentId()));
        m.put("actionable", true);
        return m;
    }

    private Map<String, Object> detectionToNotification(Detection d, LocalDateTime now, int count) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", "detect:" + d.getId());
        m.put("kind", "DETECTION");
        m.put("refId", d.getId());
        m.put("level", d.getSeverity());
        m.put("title", d.getRuleName());
        m.put("summary", truncate(d.getSummary(), 160));
        m.put("agentId", d.getAgentId());
        m.put("time", fmt(d.getCreatedAt()));
        m.put("ago", ago(d.getCreatedAt(), now));
        m.put("count", count);
        // 检测发现暂没有独立页面，先落到资产详情（点进去能看进程链上下文）
        m.put("route", "/assets/" + enc(d.getAgentId()));
        m.put("actionable", true);
        return m;
    }

    /**
     * 归一化标题用于归并键：抹掉标题里的数字与项数描述。
     *
     * <p>「发现2项异常」/「发现3项异常」归到同一类，「基线偏差告警: PROCESS」保持原样。
     * 只用于算 key，不用于展示——展示必须保留原始标题，否则用户看不到具体项数。
     */
    private static String normTitle(String title) {
        if (title == null) {
            return "";
        }
        // 去掉"发现N项"这类计数片段，再去掉所有独立数字
        return title.replaceAll("发现\\s*\\d+\\s*项", "发现N项")
                .replaceAll("\\d+", "#")
                .trim();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static int asInt(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 数据权限落到 WHERE 上，而非查出后内存过滤（否则分页与总数会骗人）。
     *
     * <h3>为什么逐级 eq，而不是 apply(sqlCondition(), sqlArgs())</h3>
     * 与 {@code AlertService.applyDataScope} 同一写法，原因见那里的注释：
     * MyBatis-Plus 的 {@code apply(String, Object...)} 不认 JDBC 的 {@code ?} 占位符
     * （它按 {@code {0}} 做文本替换），传了参数却找不到占位符会直接抛
     * {@code Please check the syntax correctness!}。表现为**非管理员 500、管理员正常**，
     * 这种不对称在开发自测时几乎发现不了。
     */
    private void applyScope(QueryWrapper<?> q, String unitColumn, DataScope scope) {
        if (scope == null || scope.isUnrestricted()) {
            return;
        }
        if (scope.getLevel() >= 1) {
            q.eq(unitColumn, scope.getUnit1());
        }
        if (scope.getLevel() >= 2) {
            q.eq("unit_level2", scope.getUnit2());
        }
        if (scope.getLevel() >= 3) {
            // 三/四级容忍未登记：终端上线时可能还没登记使用人，此时为 NULL/空串/占位符 '-'。
            // 严格等值会让三级用户看不到自己名下已采集数据的机器——不是更安全，而是不可用。
            q.and(w -> w.eq("unit_level3", scope.getUnit3())
                    .or().isNull("unit_level3")
                    .or().eq("unit_level3", "")
                    .or().eq("unit_level3", "-"));
        }
        if (scope.getLevel() >= 4) {
            q.and(w -> w.eq("unit_level4", scope.getUnit4())
                    .or().isNull("unit_level4")
                    .or().eq("unit_level4", "")
                    .or().eq("unit_level4", "-"));
        }
    }

    private Map<String, Object> scopeView(DataScope scope) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (scope == null) {
            m.put("unrestricted", true);
            return m;
        }
        m.put("unrestricted", scope.isUnrestricted());
        m.put("level", scope.getLevel());
        m.put("unit1", scope.getUnit1());
        return m;
    }

    private static <T> List<T> safe(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String fmt(LocalDateTime t) {
        return t == null ? "" : t.format(FMT);
    }

    /** 相对时间：通知里"3 分钟前"比完整时间戳更好读，也省一列宽度 */
    private static String ago(LocalDateTime t, LocalDateTime now) {
        if (t == null) {
            return "";
        }
        long sec = java.time.Duration.between(t, now).getSeconds();
        if (sec < 60) {
            return "刚刚";
        }
        if (sec < 3600) {
            return (sec / 60) + " 分钟前";
        }
        if (sec < 86400) {
            return (sec / 3600) + " 小时前";
        }
        return (sec / 86400) + " 天前";
    }

    /** 路由参数里的 agentId 只含 [A-Z0-9-]，但仍做一次编码，避免以后引入特殊字符时出错 */
    private static String enc(String s) {
        return s == null ? "" : DataScopeHeaders.encode(s);
    }
}
