package com.xdr.insight.mapper;

import com.xdr.insight.model.TriageItem;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

@Mapper
public interface TriageItemMapper {

    @Insert("""
            INSERT INTO triage_item
              (id, agent_id, host_name, unit_level1, unit_level2, unit_level3, unit_level4,
               subject_type, subject_ref, subject_title,
               priority_score, priority_basis, risk_level,
               triage_status, disposition, triage_rule, created_at, updated_at)
            VALUES
              (#{id}, #{agentId}, #{hostName}, #{unitLevel1}, #{unitLevel2}, #{unitLevel3}, #{unitLevel4},
               #{subjectType}, #{subjectRef}, #{subjectTitle},
               #{priorityScore}, #{priorityBasis}, #{riskLevel},
               'PENDING', 'UNREVIEWED', #{triageRule}, NOW(), NOW())
            ON DUPLICATE KEY UPDATE
              -- 主机名与单位必须在这里也更新。
              -- 曾经漏掉它们，导致第一次扫描时 host_name 为 NULL（那时目录还没接上），
              -- 之后每次 upsert 都"更新成功"但 host_name 永远保持 NULL ——
              -- 而 subject_title 是更新字段，所以标题里有主机名、字段里却是空。
              -- 这种"一个字段对、另一个字段错"的错位极难从界面看出来。
              host_name = VALUES(host_name),
              unit_level1 = VALUES(unit_level1),
              unit_level2 = VALUES(unit_level2),
              unit_level3 = VALUES(unit_level3),
              unit_level4 = VALUES(unit_level4),
              subject_title = VALUES(subject_title),
              priority_score = VALUES(priority_score),
              priority_basis = VALUES(priority_basis),
              risk_level = VALUES(risk_level),
              triage_rule = VALUES(triage_rule),
              -- 陈旧重判：研判结论有时效。一台终端 12 小时前被判"误报"，
              -- 之后又冒出新告警，旧结论就不再成立。若不重置状态，
              -- 这台机器会永远停在旧结论上——队列看起来"已研判"，实际是过期信息。
              -- 只在超过 12 小时时重置，避免每 10 分钟扫描一次就把同一台机器反复送进模型。
              triage_status = CASE
                  WHEN triage_status = 'DONE' AND triaged_at < DATE_SUB(NOW(), INTERVAL 12 HOUR)
                  THEN 'PENDING' ELSE triage_status END,
              updated_at = NOW()
            """)
    int upsert(TriageItem item);

    /**
     * 待研判队列：按优先级倒序。
     * 这是最高频的访问路径，走 idx_queue 覆盖索引。
     */
    @Select("""
            SELECT * FROM triage_item
            WHERE deleted = 0
              AND triage_status IN ('PENDING', 'DONE', 'FAILED')
            ORDER BY
              CASE disposition WHEN 'UNREVIEWED' THEN 0 ELSE 1 END,
              priority_score DESC,
              created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<TriageItem> queue(@Param("offset") int offset, @Param("limit") int limit);

    @Select("""
            SELECT COUNT(*) FROM triage_item
            WHERE deleted = 0 AND triage_status IN ('PENDING', 'DONE', 'FAILED') AND disposition = 'UNREVIEWED'
            """)
    int pendingCount();

    @Select("SELECT * FROM triage_item WHERE id = #{id} AND deleted = 0")
    TriageItem byId(@Param("id") String id);

    /** 取待研判的项，限制批量，避免一次拉太多把模型预算烧光 */
    @Select("""
            SELECT * FROM triage_item
            WHERE deleted = 0 AND triage_status = 'PENDING'
            ORDER BY priority_score DESC
            LIMIT #{limit}
            """)
    List<TriageItem> takePending(@Param("limit") int limit);

    @Update("UPDATE triage_item SET triage_status = 'RUNNING', updated_at = NOW() WHERE id = #{id}")
    int markRunning(@Param("id") String id);

    @Update("""
            UPDATE triage_item SET
              triage_status = 'DONE', verdict = #{verdict}, verdict_label = #{verdictLabel},
              confidence = #{confidence}, confidence_basis = #{confidenceBasis},
              conclusion = #{conclusion}, evidence_chain = #{evidenceChain},
              hypotheses = #{hypotheses}, actions = #{actions},
              llm_model = #{llmModel}, duration_ms = #{durationMs},
              triaged_at = NOW(),
              disposition = #{disposition},
              updated_at = NOW()
            WHERE id = #{id}
            """)
    int markDone(TriageItem item);

    @Update("""
            UPDATE triage_item SET triage_status = 'FAILED', error_msg = #{error},
              duration_ms = #{durationMs}, updated_at = NOW()
            WHERE id = #{id}
            """)
    int markFailed(@Param("id") String id, @Param("error") String error,
            @Param("durationMs") Long durationMs);

    @Update("""
            UPDATE triage_item SET disposition = #{disposition}, disposition_by = #{by},
              disposition_note = #{note}, disposition_at = NOW(), updated_at = NOW()
            WHERE id = #{id} AND deleted = 0
            """)
    int dispose(@Param("id") String id, @Param("disposition") String disposition,
            @Param("by") String by, @Param("note") String note);

    /** 队列统计：按风险等级与处置状态分组，供看板头部展示 */
    @Select("""
            SELECT risk_level AS riskLevel, disposition AS disposition, COUNT(*) AS cnt
            FROM triage_item WHERE deleted = 0
            GROUP BY risk_level, disposition
            """)
    List<Map<String, Object>> stats();

    /**
     * 一致率：人采纳了多少、驳回多少。
     * 对应 Google SecOps 的 verdict alignment——没有这个指标，
     * 就永远说不清"这个功能到底准不准"。
     *
     * <p>升级（ESCALATED）不计入分母：它是"人去处理"而不是"对结论表态"。
     * 把它算进 total 会让一致率随处理量波动，指标就失真了。
     * 升级率单独由 upEscalated 返回——它衡量的是另一件事：
     * 如果升级率很高，说明机器的结论没让人放心，功能没帮上忙。
     */
    @Select("""
            SELECT
              SUM(CASE WHEN agreed = 1 THEN 1 ELSE 0 END) AS agreed,
              SUM(CASE WHEN agreed = 0 THEN 1 ELSE 0 END) AS disagreed,
              COUNT(*) AS total,
              SUM(CASE WHEN human_verdict = 'ESCALATED' THEN 1 ELSE 0 END) AS escalated
            FROM triage_feedback
            WHERE created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)
              AND human_verdict <> 'ESCALATED'
            """)
    Map<String, Object> agreement(@Param("days") int days);

    /** 升级数单独查（上面那条 SQL 已排除 ESCALATED，所以要单独取） */
    @Select("""
            SELECT COUNT(*) FROM triage_feedback
            WHERE created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY)
              AND human_verdict = 'ESCALATED'
            """)
    int escalatedCount(@Param("days") int days);

    @Insert("""
            INSERT INTO triage_feedback
              (id, item_id, agent_verdict, human_verdict, agreed, note, operator)
            VALUES (#{id}, #{itemId}, #{agentVerdict}, #{humanVerdict}, #{agreed}, #{note}, #{operator})
            """)
    int addFeedback(@Param("id") String id, @Param("itemId") String itemId,
            @Param("agentVerdict") String agentVerdict, @Param("humanVerdict") String humanVerdict,
            @Param("agreed") int agreed, @Param("note") String note,
            @Param("operator") String operator);

    @Delete("UPDATE triage_item SET deleted = 1, updated_at = NOW() WHERE id = #{id}")
    int softDelete(@Param("id") String id);
}
