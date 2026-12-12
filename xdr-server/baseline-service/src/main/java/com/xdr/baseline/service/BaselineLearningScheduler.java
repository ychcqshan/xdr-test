package com.xdr.baseline.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xdr.baseline.mapper.BaselineMapper;
import com.xdr.baseline.model.Baseline;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 学习收尾调度。
 *
 * 原来只有 @EnableScheduling 却没有任何 @Scheduled，基线一旦进入 LEARNING 就永远停在那里：
 * 时间到了没人成稿，前端点「固化为基线」又因为状态不是 PENDING_REVIEW 而必然失败。
 *
 * 这里每 10 分钟扫一次到期的学习任务，逐条完结；单条失败不影响其余。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaselineLearningScheduler {

    private final BaselineMapper baselineMapper;
    private final BaselineService baselineService;

    /** 启动后先等 2 分钟，避免和服务冷启动的建连、探针首轮上报抢资源 */
    @Scheduled(initialDelay = 120_000, fixedDelay = 600_000)
    public void finishExpiredLearning() {
        List<Baseline> expired = baselineMapper.selectList(
                new LambdaQueryWrapper<Baseline>()
                        .eq(Baseline::getStatus, "LEARNING")
                        .le(Baseline::getLearningEnd, LocalDateTime.now()));

        if (expired.isEmpty()) {
            return;
        }
        log.info("学习到期 {} 条，开始成稿", expired.size());
        for (Baseline b : expired) {
            try {
                Map<String, Object> result = baselineService.finishLearning(b.getAgentId(), b.getType());
                log.info("学习完结 agent={} type={} 结果={}", b.getAgentId(), b.getType(), result.get("reason") != null
                        ? result.get("reason") : ("成稿 " + result.get("kept") + " 条"));
            } catch (Exception e) {
                log.warn("学习完结失败 agent={} type={}: {}", b.getAgentId(), b.getType(), e.getMessage());
            }
        }
    }
}
