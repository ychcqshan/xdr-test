import org.springframework.security.crypto.bcrypt.BCrypt;

/**
 * 离线生成 / 校验 BCrypt 口令哈希。
 *
 * <p>为什么不直接装依赖：本机没有 python bcrypt 模块，也不想为了改一次口令
 * 往项目里加一个只在排查时用到的依赖。spring-security-crypto 本来就在本地
 * maven 仓库里（auth-service 编译要用），单文件源码启动即可调用，用完即弃。
 *
 * <p>用法：
 *   java -cp <jar> PwTool.java hash  <明文>            -> 打印一个 $2a$ 哈希
 *   java -cp <jar> PwTool.java check <明文> <已有哈希>  -> 打印 MATCH / NO_MATCH
 *
 * <p>先 check 再 hash：先拿已知能登录成功的口令去校验库里那条哈希，
 * 确认工具本身判断正确，再用它生成新哈希写库。顺序反了就等于
 * 用一个没验证过的工具去覆盖唯一能登录的凭据。
 */
public class PwTool {
    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("usage: hash <plain> | check <plain> <hash>");
            return;
        }
        String mode = args[0];
        if ("hash".equals(mode)) {
            // strength 10 与服务侧 BCryptPasswordEncoder 默认强度一致；
            // 强度不一致的哈希仍能校验成功，但每次登录的耗时会与其它账号不同
            System.out.println(BCrypt.hashpw(args[1], BCrypt.gensalt(10)));
        } else if ("check".equals(mode)) {
            if (args.length < 3) {
                System.out.println("usage: check <plain> <hash>");
                return;
            }
            try {
                System.out.println(BCrypt.checkpw(args[1], args[2]) ? "MATCH" : "NO_MATCH");
            } catch (IllegalArgumentException e) {
                // 哈希格式不合法（不是 $2a/$2b/$2y 开头）时 checkpw 会抛
                System.out.println("BAD_HASH: " + e.getMessage());
            }
        } else {
            System.out.println("unknown mode: " + mode);
        }
    }
}
