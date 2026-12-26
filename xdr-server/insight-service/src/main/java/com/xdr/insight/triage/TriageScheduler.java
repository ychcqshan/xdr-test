package com.xdr.insight.triage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 主动研判的定时驱动。
 *
 * <p>两个节奏分开跑，因为两者成本差两个数量级：
 * <ul>
 *   <li><b>扫描</b>（{@link TriageScanner}，纯 SQL/HTTP，不调模型）跑得勤，
 *       每 10 分钟一次。它便宜，勤跑才能让队列新鲜。</li>
 *   <li><b>研判</b>（{@link TriageRunner}，每次都调模型）跑得慢，每 15 分钟一批 3 条。
 *       一批约 8~16 秒，一天理论上限约 288 条——够覆盖真实待研判量，
 *       又不会在模型调价时一夜烧掉预算。</li>
 * </ul>
 *
 * <p>为什么不让扫描跟着研判一起跑：扫描快了才能及时发现"新冒出来的高危终端"，
 * 让它立刻排到队首等人看。如果扫描也 15 分钟一次，最坏情况下高危项要等半小时
 * 才进队列——而值班人员最关心的恰恰是"刚出事的那几分钟"。
 *
 * <p>两个任务都做了「单机不重入」保护：上一轮还没跑完就跳过本轮。
 * 没有这层保护，扫描在告警风暴时可能超过 10 分钟，定时器会把它们堆叠起来，
 * 越堆越慢，最后互相拖死。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TriageScheduler {

    private final TriageScanner scanner;
    private final TriageRunner runner;

    /** 总开关：默认关闭，避免部署即烧模型预算。打开由运营在配置里显式决定。 */
    @Value("${insight.triage.enabled:false}")
    private boolean enabled;

    private volatile boolean scanning = false;
    private volatile boolean running = false;

    /** 每 10 分钟扫一遍，把值得看的终端放进队列 */
    @Scheduled(cron = "${insight.triage.scan-cron:0 */10 * * * ?}")
    public void scan() {
        if (!enabled) {
            return;
        }
        if (scanning) {
            log.warn("上一轮扫描尚未结束，跳过本轮");
            return;
        }
        scanning = true;
        try {
            int n = scanner.scan();
            if (n > 0) {
                log.info("主动研判扫描入队 {} 条", n);
            }
        } catch (Exception e) {
            // 扫描失败不能静默：队列不更新会让人误以为"今天没有需要研判的机器"
            log.error("主动研判扫描失败：{}", e.getMessage(), e);
        } finally {
            scanning = false;
        }
    }

    /** 每 15 分钟研判一批（默认 3 条），慢而稳 */
    @Scheduled(cron = "${insight.triage.run-cron:0 */15 * * * ?}")
    public void run() {
        if (!enabled) {
            return;
        }
        if (running) {
            log.warn("上一批判研尚未结束，跳过本轮");
            return;
        }
        running = true;
        try {
            int ok = runner.runBatch();
            if (ok > 0) {
                log.info("主动研判完成 {} 条", ok);
            }
        } catch (Exception e) {
            log.error("主动研判执行失败：{}", e.getMessage(), e);
        } finally {
            running = false;
        }
    }
}
