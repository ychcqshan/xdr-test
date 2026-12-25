package com.xdr.threat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xdr.threat.model.Alert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface AlertMapper extends BaseMapper<Alert> {

    @Select("SELECT level, COUNT(*) as count FROM `alert` WHERE deleted=0 GROUP BY level")
    List<Map<String, Object>> countByLevel();

    @Select("SELECT status, COUNT(*) as count FROM `alert` WHERE deleted=0 GROUP BY status")
    List<Map<String, Object>> countByStatus();

    @Select("SELECT DATE(created_at) as date, COUNT(*) as count FROM `alert` WHERE deleted=0 AND created_at >= DATE_SUB(NOW(), INTERVAL #{days} DAY) GROUP BY DATE(created_at) ORDER BY date")
    List<Map<String, Object>> countByDay(int days);

    /*
     * ============================================================
     * 组织范围裁剪：三条统计的公共 SQL 片段
     * ============================================================
     *
     * 这里刻意**不使用 ${scopeCond} 文本替换**，改为按 level 逐级 <if> 拼接。
     *
     * 原因：${} 是字符串直接插入 SQL。当前它的取值只来自 DataScope.sqlConditionNamed()，
     * 而该方法产出的片段仅含固定列名与 #{uN}，所以现网是安全的 —— 但这份安全建立在一个
     * **看不见的契约**上：任何后来者只要换成"把请求参数拼进去"，立刻就是注入漏洞，
     * 而代码审查时 ${scopeCond} 看起来和普通变量没有区别，很难察觉。
     * 这类"依赖调用方守规矩"的写法在安全关键路径上不应存在。
     *
     * 改成 <if> 之后：条件分支由 level（int）决定，值全部走 #{u1..u4} 绑定，
     * 不存在任何字符串拼接，也就不存在注入面。
     *
     * 片段语义必须与 DataScope.sqlCondition() 严格一致（三/四级容忍 NULL、空串、'-'），
     * 两处若漂移会导致"页面看到的条数"与"顶部统计"对不上。
     * 有回归测试覆盖：scripts/datascope_sql_test.py。
     */

    /** 按组织范围统计风险等级分布 */
    @Select("<script>"
            + "SELECT level, COUNT(*) as count FROM `alert` WHERE deleted=0 "
            + "<if test='level &gt;= 1'> AND unit_level1 = #{u1} </if>"
            + "<if test='level &gt;= 2'> AND unit_level2 = #{u2} </if>"
            + "<if test='level &gt;= 3'> AND (unit_level3 = #{u3} OR unit_level3 IS NULL"
            + " OR unit_level3 = '' OR unit_level3 = '-') </if>"
            + "<if test='level &gt;= 4'> AND (unit_level4 = #{u4} OR unit_level4 IS NULL"
            + " OR unit_level4 = '' OR unit_level4 = '-') </if>"
            + "GROUP BY level"
            + "</script>")
    List<Map<String, Object>> countByLevelScoped(@Param("level") int level,
            @Param("u1") String u1, @Param("u2") String u2,
            @Param("u3") String u3, @Param("u4") String u4);

    /** 按组织范围统计近 N 天趋势 */
    @Select("<script>"
            + "SELECT DATE(created_at) as date, COUNT(*) as count FROM `alert` "
            + "WHERE deleted=0 AND created_at &gt;= DATE_SUB(NOW(), INTERVAL #{days} DAY) "
            + "<if test='level &gt;= 1'> AND unit_level1 = #{u1} </if>"
            + "<if test='level &gt;= 2'> AND unit_level2 = #{u2} </if>"
            + "<if test='level &gt;= 3'> AND (unit_level3 = #{u3} OR unit_level3 IS NULL"
            + " OR unit_level3 = '' OR unit_level3 = '-') </if>"
            + "<if test='level &gt;= 4'> AND (unit_level4 = #{u4} OR unit_level4 IS NULL"
            + " OR unit_level4 = '' OR unit_level4 = '-') </if>"
            + "GROUP BY DATE(created_at) ORDER BY date"
            + "</script>")
    List<Map<String, Object>> countByDayScoped(@Param("days") int days,
            @Param("level") int level,
            @Param("u1") String u1, @Param("u2") String u2,
            @Param("u3") String u3, @Param("u4") String u4);

    /**
     * 按「终端 × 入库单位」聚合，供安全概览的单位排名使用。
     *
     * <h3>为什么不直接在 SQL 里 GROUP BY unit_level1</h3>
     * 那样会把 {@code unit_level1} 为空/为占位符的存量告警**整行丢掉**，于是
     * 一个「233 条告警、列表里每行都写着某单位」的环境，排名图却显示"暂无数据"。
     * 同一屏上两个数字互相矛盾，用户只会判定排名图是假的。
     *
     * <h3>为什么也不在 SQL 里做组织范围裁剪</h3>
     * 范围条件同样是拿 {@code alert.unit_level1} 比 {@code scope.unit1}。存量告警这一列是空的，
     * 一旦在 SQL 里先裁，非管理员（level≥1）看到的结果会比管理员更空——
     * 而且凭据"空单位"这一事实永远补不回来，回填只能发生在回到内存之后。
     * 所以这里**不带任何范围/过滤条件**，只把「终端 × 单位」的计数完整捞上来，
     * 回填与裁剪统一在 Service 层按同一口径做。当前数据量（终端级组合数十行）足以支撑。
     */
    @Select("SELECT agent_id AS agentId, unit_level1 AS unitLevel1, "
            + "COUNT(*) AS total, "
            + "SUM(CASE WHEN status='NEW' THEN 1 ELSE 0 END) AS pending, "
            + "SUM(CASE WHEN level IN ('CRITICAL','HIGH') THEN 1 ELSE 0 END) AS severe "
            + "FROM `alert` WHERE deleted=0 "
            + "GROUP BY agent_id, unit_level1")
    List<Map<String, Object>> rankByAgentUnit();
}
