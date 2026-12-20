package com.xdr.common.datascope;

import jakarta.servlet.http.HttpServletRequest;
import lombok.Getter;
import lombok.ToString;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 数据可见范围。
 *
 * 规则（用户需求原文）：
 *   - 一级单位：看全部
 *   - 二级单位：看本单位及其下级所属单位
 *   - 三级单位：看本单位及其下级单位或部门
 *
 * 实现方式：把"当前用户在哪一级、该级叫什么"翻译成 SQL 条件。
 * 组织是 1→2→3→4 四级树，某级单位能看到的数据 = 该级单位值为自己，
 * 且逐级前缀匹配（一、二级相同，三、四级任其下）。
 *
 * <h3>为什么按"前缀 + 本级"而不是查组织表</h3>
 * 项目里没有独立的组织树表，单位信息是四个平铺字符串列冗余在业务表上的
 * （asset / alert / user_info 都是）。这种情况下前缀匹配是唯一可行的裁剪方式，
 * 且不需要新增表、不需要维护父子关系——代价是改单位名要同步刷历史数据。
 *
 * <h3>和角色的关系</h3>
 * ADMIN 视为一级（见 {@link #unrestricted()}），天然看全部，不受组织限制；
 * 其余角色一律按组织裁剪。这条是有意的：管理员是平台维护者，
 * 而不是某个单位的业务用户，如果也受组织限制，平台出问题时没人能排查。
 */
@Getter
@ToString
public class DataScope {

    /** 是否不受限（一级单位或 ADMIN） */
    private final boolean unrestricted;

    /** 生效层级：1/2/3/4，0 表示无限制 */
    private final int level;

    private final String unit1;
    private final String unit2;
    private final String unit3;
    private final String unit4;
    private final String dept;

    private DataScope(boolean unrestricted, int level,
            String unit1, String unit2, String unit3, String unit4, String dept) {
        this.unrestricted = unrestricted;
        this.level = level;
        this.unit1 = unit1;
        this.unit2 = unit2;
        this.unit3 = unit3;
        this.unit4 = unit4;
        this.dept = dept;
    }

    public static DataScope unrestricted() {
        return new DataScope(true, 0, null, null, null, null, null);
    }

    /**
     * 由登录用户属性推导可见范围。
     *
     * 判定顺序：ADMIN → 一级 → 二级 → 三级 → 四级 → 都没有则不限（不裁剪）。
     *
     * 最后一条"都没有则不限"是刻意的：历史账号（例如线上唯一的 admin）组织字段全是 NULL，
     * 如果按"无组织=看不到任何数据"处理，升级后所有人打开列表都是空的，
     * 属于比越权更严重的可用性事故。等组织信息补齐后，这条兜底自然失效。
     */
    public static DataScope of(String role, String unit1, String unit2,
            String unit3, String unit4, String dept) {
        if ("ADMIN".equalsIgnoreCase(role)) {
            return unrestricted();
        }
        if (!StringUtils.hasText(unit1)) {
            return unrestricted();
        }
        if (!StringUtils.hasText(unit2)) {
            return new DataScope(false, 1, unit1, null, null, null, null);
        }
        if (!StringUtils.hasText(unit3)) {
            return new DataScope(false, 2, unit1, unit2, null, null, null);
        }
        if (!StringUtils.hasText(unit4)) {
            return new DataScope(false, 3, unit1, unit2, unit3, null, dept);
        }
        return new DataScope(false, 4, unit1, unit2, unit3, unit4, dept);
    }

    /**
     * 从当前请求上下文取数据范围。
     *
     * 头由网关在 JWT 校验通过后注入，服务直连（绕过网关）时这些头不存在，
     * 此时返回 {@link #unrestricted()}——保持与升级前一致的行为，
     * 避免内部调用（服务间 RestTemplate）被误裁空。
     */
    public static DataScope current() {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs == null) {
            return unrestricted();
        }
        HttpServletRequest req = attrs.getRequest();
        if (req == null) {
            return unrestricted();
        }
        return of(decoded(req, "X-User-Role"),
                decoded(req, "X-User-Unit1"),
                decoded(req, "X-User-Unit2"),
                decoded(req, "X-User-Unit3"),
                decoded(req, "X-User-Unit4"),
                decoded(req, "X-User-Dept"));
    }

    /**
     * 读取身份头并解码。
     *
     * <h3>为什么必须解码</h3>
     * 头里只允许可见 ASCII，中文单位名由网关百分号编码后写入
     * （原因见 {@link DataScopeHeaders}）。Tomcat 解出来的仍是 {@code %E6%9F%90} 形态，
     * 不解码就会拿编码串去比库里的真值，结果恒为不相等——表现为"所有非管理员列表空白"。
     * 纯 ASCII 的旧头不受影响：{@link DataScopeHeaders#decode} 无 {@code %} 时原样返回。
     */
    private static String decoded(HttpServletRequest req, String name) {
        return DataScopeHeaders.decode(req.getHeader(name));
    }

    /** 供不依赖请求上下文的调用方（如服务间接口）显式构造，语义同 {@link #of} */
    public static DataScope ofHeaders(String role, String unit1, String unit2, String unit3,
            String unit4, String dept) {
        return of(role, unit1, unit2, unit3, unit4, dept);
    }

    /**
     * 判断一条已取出的业务记录是否落在当前可见范围内。
     *
     * <h3>为什么要有这个方法</h3>
     * 「列表已裁剪」不等于「详情不能越权」：资产、告警、基线等服务的详情类接口
     * 入参是 agentId / alertId / baselineId，只要不单独校验归属，
     * 把 id 拼进 URL 就能读到其他单位的数据。这类校验原先在
     * {@code AssetService} 与 {@code AlertService} 里各写了一份，
     * 两边的三/四级容错口径已经开始漂移；再让 baseline、compliance 各抄一份，
     * 四份实现迟早会有一份写错，而写错的那份**不会报错**，只会安静地多给或少给数据。
     * 因此把判定收敛到这里，作为唯一口径。
     *
     * <h3>为什么逐级比较而不是用前缀匹配</h3>
     * 单位名之间不存在前缀包含关系（"省公司"与"省公司二部"是并列的兄弟，
     * 不是父子），用 {@code startsWith} 会把同级单位互相放进来。真正的层级语义
     * 由"当前用户停在哪一级"决定：level=2 只比到第二级，
     * 该单位下所有三级、四级记录都算自己人。
     *
     * <h3>三/四级为什么容忍空与 '-'</h3>
     * 与 {@link #sqlCondition()} 保持一致：终端上线时可能尚未登记使用人，
     * 此时三/四级天然为 NULL 或占位符 '-'。严格比对会让三级用户看不到
     * 自己名下已经采集到数据的机器——那不是更安全，而是数据不可用。
     * 这条口径必须与 SQL 裁剪完全相同，否则会出现"列表里有、点进去说不存在"。
     *
     * @param unit1 记录的一级单位，以下各级同
     * @return true 表示可见
     */
    public boolean allows(String unit1, String unit2, String unit3, String unit4) {
        if (unrestricted) {
            return true;
        }
        if (level >= 1 && !sameUnit(this.unit1, unit1)) {
            return false;
        }
        if (level >= 2 && !sameUnit(this.unit2, unit2)) {
            return false;
        }
        if (level >= 3 && !sameUnitOrUnregistered(this.unit3, unit3)) {
            return false;
        }
        if (level >= 4 && !sameUnitOrUnregistered(this.unit4, unit4)) {
            return false;
        }
        return true;
    }

    /** 一级、二级是必填归属，缺失视为不匹配（与 SQL 的 = 语义一致） */
    private static boolean sameUnit(String expected, String actual) {
        if (!StringUtils.hasText(expected)) {
            // 当前用户该级为空（正常不会发生，of() 已保证），按不限制处理避免误裁
            return true;
        }
        return expected.equals(actual);
    }

    /** 三、四级：记录侧未登记（NULL / 空串 / '-'）时放行 */
    private static boolean sameUnitOrUnregistered(String expected, String actual) {
        if (!StringUtils.hasText(expected)) {
            return true;
        }
        if (!StringUtils.hasText(actual) || "-".equals(actual)) {
            return true;
        }
        return expected.equals(actual);
    }

    /**
     * 生成 SQL 过滤片段。
     *
     * 返回 null 表示不限制。否则返回形如：
     *   unit_level1 = ? AND unit_level2 = ? AND (unit_level3 = ? OR ...)
     * 由调用方以参数化方式拼接，避免注入。
     *
     * <h3>为什么三四级要容忍 NULL / 空串 / 占位符</h3>
     * asset 表本身只有 unit_level1/2 两列，三四级只存在于 asset_user（使用人登记）。
     * 也就是说"终端已上线但还没登记使用人"时，unit_level3/4 天然为 NULL。
     * 如果写成严格等于，三级单位用户登录后看到的是一条空列表——数据没丢，
     * 但完全无法使用，这比多看到本二级单位内的几条记录严重得多。
     *
     * <h3>关于 '-'</h3>
     * 线上实测发现历史数据里空层级被写成了 '-' 字面量（前端表单把空值序列化所致，
     * 6 条 asset_user 里有 5 条 unit_level4 = '-'）。若不把它算作"未登记"，
     * 四级单位用户会被这个占位符挡掉全部记录。因此这里一并容忍。
     * 选择在查询侧兼容而不是批量刷数据：改数据会影响其他未知消费方，
     * 而查询侧兼容是无副作用的。
     *
     * @return 条件表达式，null 表示无限制
     */
    public String sqlCondition() {
        if (unrestricted) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (level >= 1) {
            sb.append("unit_level1 = ?");
        }
        if (level >= 2) {
            sb.append(" AND unit_level2 = ?");
        }
        if (level >= 3) {
            sb.append(" AND (unit_level3 = ? OR unit_level3 IS NULL"
                    + " OR unit_level3 = '' OR unit_level3 = '-')");
        }
        if (level >= 4) {
            sb.append(" AND (unit_level4 = ? OR unit_level4 IS NULL"
                    + " OR unit_level4 = '' OR unit_level4 = '-')");
        }
        return sb.toString();
    }

    /** 与 {@link #sqlCondition()} 对应的参数，按 level 顺序 */
    public Object[] sqlArgs() {
        if (unrestricted) {
            return new Object[0];
        }
        return switch (level) {
            case 1 -> new Object[] { unit1 };
            case 2 -> new Object[] { unit1, unit2 };
            case 3 -> new Object[] { unit1, unit2, unit3 };
            case 4 -> new Object[] { unit1, unit2, unit3, unit4 };
            default -> new Object[0];
        };
    }

    /**
     * 生成用 MyBatis 命名占位符（{@code #{u1}}）的 SQL 过滤片段。
     *
     * <h3>现状：已不再被生产代码使用（保留供参考与查询调试）</h3>
     * 它当初是为配合 {@code @Select} 里的 {@code ${scopeCond}} 文本替换而写的，
     * 因为那一版产出的是 {@code ?}，MyBatis 在注解 SQL 里不认位置占位符。
     * <p>
     * v2.16.1 起 {@code AlertMapper} 的三条统计改为按 {@code level} 逐级 {@code <if>}
     * 拼接、值全部走 {@code #{uN}} 绑定，**彻底移除了 {@code ${}} 文本替换**。
     * 原因：{@code ${}} 的安全性依赖"调用方只传固定片段"这一隐含契约，
     * 后来者稍一改动就是注入漏洞，而代码审查时很难看出来。
     *
     * <h3>为什么保留这个方法</h3>
     * 它的语义（含三/四级容忍 NULL/空串/'-'）是 SQL 裁剪口径的**可读规格**，
     * 排查"页面条数与统计对不上"时需要一份人能直接读的条件表达式。
     * 新代码不应调用它 —— 需要裁剪请用 {@link #sqlCondition()}（MyBatis-Plus apply）
     * 或直接在 Mapper 里写 {@code <if>} 分支。
     *
     * @return 命名占位符条件，null 表示无限制
     * @deprecated 不要在新增 SQL 里配合 {@code ${}} 使用，改为 Mapper 内显式 {@code <if>} 分支
     */
    @Deprecated
    public String sqlConditionNamed() {
        if (unrestricted) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (level >= 1) {
            sb.append("unit_level1 = #{u1}");
        }
        if (level >= 2) {
            sb.append(" AND unit_level2 = #{u2}");
        }
        if (level >= 3) {
            sb.append(" AND (unit_level3 = #{u3} OR unit_level3 IS NULL"
                    + " OR unit_level3 = '' OR unit_level3 = '-')");
        }
        if (level >= 4) {
            sb.append(" AND (unit_level4 = #{u4} OR unit_level4 IS NULL"
                    + " OR unit_level4 = '' OR unit_level4 = '-')");
        }
        // level 异常（例如 0 但 unrestricted=false 的非法组合）时返回 null 而不是空串：
        // Mapper 里 <if test='scopeCond != null'> 对空串仍判为真，会拼出 "... AND ()" 导致语法错误
        return sb.length() == 0 ? null : sb.toString();
    }
}
