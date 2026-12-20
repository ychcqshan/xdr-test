import com.xdr.common.datascope.DataScopeHeaders;

/**
 * DataScopeHeaders 编解码对拍：直接跑真实 Java 实现，与
 * scripts/header_encoding_test.py 中的 Python 规格互证。
 *
 * 为什么要有这一份：Python 脚本里的 encode/decode 是"规格说明"，
 * 但它跑的是自己的实现，证明不了 Java 侧等价。两者必须逐条一致，
 * 否则网关/服务之间会出现"一边编一边解不上"的隐性错位。
 *
 * 编译运行（工作区内，不要用 /tmp，Git Bash 的 /tmp 与 java 的 -cp 不通）：
 *   javac -encoding UTF-8 -cp "<common.jar>" -d artifacts/hdcheck scripts/HeaderEncodingCheck.java
 *   java -Dfile.encoding=UTF-8 -cp "<common.jar>;artifacts/hdcheck" HeaderEncodingCheck
 */
public class HeaderEncodingCheck {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        System.out.println("[1] encode");
        eq("纯 ASCII 原样", DataScopeHeaders.encode("GroupA"), "GroupA");
        eq("空串", DataScopeHeaders.encode(""), "");
        eq("null", DataScopeHeaders.encode(null), null);
        eq("中文编码", DataScopeHeaders.encode("某集团公司"),
                "%E6%9F%90%E9%9B%86%E5%9B%A2%E5%85%AC%E5%8F%B8");
        // 空格 0x20 属可打印 ASCII，快速路径原样保留，避免改写纯 ASCII 值
        eq("纯 ASCII 值空格原样", DataScopeHeaders.encode("A B"), "A B");
        // 但一旦进入编码分支，空格必须变成 %20（URLEncoder 会给 '+'，故 replace）
        eq("非 ASCII 值空格编 %20", DataScopeHeaders.encode("某 A"), "%E6%9F%90%20A");
        eq("含 + 原样", DataScopeHeaders.encode("A+B"), "A+B");
        eq("含 % 必须编码", DataScopeHeaders.encode("100%"), "100%25");
        eq("制表符编码", DataScopeHeaders.encode("A\tB"), "A%09B");

        System.out.println("[2] decode");
        eq("无 % 原样", DataScopeHeaders.decode("GroupA"), "GroupA");
        eq("null", DataScopeHeaders.decode(null), null);
        eq("中文还原", DataScopeHeaders.decode("%E6%9F%90%E9%9B%86%E5%9B%A2%E5%85%AC%E5%8F%B8"), "某集团公司");
        eq("%20 还原空格", DataScopeHeaders.decode("A%20B"), "A B");
        // 关键：'+' 是合法头字符，不能被当成空格（URLDecoder 会这么做，所以没用它）
        eq("+ 不当空格", DataScopeHeaders.decode("A+B"), "A+B");
        eq("小写十六进制", DataScopeHeaders.decode("%e6%9f%90"), "某");
        eq("非法序列原样", DataScopeHeaders.decode("50%zz"), "50%zz");
        eq("截断序列原样", DataScopeHeaders.decode("A%2"), "A%2");
        eq("单个 % 原样", DataScopeHeaders.decode("100%"), "100%");

        System.out.println("[3] 往返等值");
        String[] cases = {
                "某集团公司", "某数科公司", "总公司/分公司", "A公司 B部门", "A+B公司",
                "100%安全", "研发中心（一部）", "a-b_c.d", "中文 English 混合",
                "全角：；（）", "-",
        };
        for (String c : cases) {
            eq("往返 " + c, DataScopeHeaders.decode(DataScopeHeaders.encode(c)), c);
        }

        System.out.println("\n通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.exit(1);
        }
    }

    private static void eq(String name, String actual, String expected) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (ok) {
            pass++;
            System.out.println("  [OK]   " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + "  expected=[" + expected
                    + "] actual=[" + actual + "]");
        }
    }
}
