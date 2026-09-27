import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * BCrypt 密码哈希生成工具
 *
 * <p><b>用途</b>：为运营账号生成 BCrypt 密码哈希，用于写入 {@code sql/02-init-data.sql}
 * 或手动添加新的运营账号。</p>
 *
 * <p><b>为什么需要这个工具</b>：BCrypt 每次加密都会生成<b>随机盐</b>，
 * 所以哈希值无法手写、也无法用 SQL 函数生成。
 * 必须在 Java 侧用 {@code BCryptPasswordEncoder} 生成后写入数据库。</p>
 *
 * <p><b>运行方式</b>（在项目根目录执行）：</p>
 * <pre>
 *   # 1. 导出依赖 classpath（只需执行一次）
 *   mvn dependency:build-classpath -Dmdep.outputFile=target/cp.txt
 *
 *   # 2. 编译本工具
 *   javac -encoding UTF-8 -cp "target/classes;$(cat target/cp.txt)" -d target/tools tools/GeneratePasswordHash.java
 *
 *   # 3. 运行（默认生成 "admin123456" 的哈希）
 *   java -cp "target/classes;target/tools;$(cat target/cp.txt)" GeneratePasswordHash
 *
 *   # 3'. 或指定要加密的密码
 *   java -cp "target/classes;target/tools;$(cat target/cp.txt)" GeneratePasswordHash 你的密码
 * </pre>
 *
 * <p><b>⚠️ 验证哈希是否正确</b>：生成后应立刻用 {@code matches} 反向验证一次
 * （本工具已内置验证步骤）。这是避免「哈希写错导致登录不上」的必要习惯。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public class GeneratePasswordHash {

    /**
     * 默认密码（与 sql/02-init-data.sql 中的注释保持一致）
     */
    private static final String DEFAULT_PASSWORD = "admin123456";

    public static void main(String[] args) {
        String rawPassword = args.length > 0 ? args[0] : DEFAULT_PASSWORD;

        // ⚠️ strength 必须与 PasswordConfig.BCRYPT_STRENGTH 保持一致（本项目为 10），
        //    否则虽然能验证通过（BCrypt 哈希串自带 strength 信息），
        //    但不同强度的哈希混用会让「校验耗时」不可预测。
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);

        String hash = encoder.encode(rawPassword);

        // 反向验证：确保生成的哈希确实能匹配原密码
        boolean verified = encoder.matches(rawPassword, hash);

        System.out.println("========================================");
        System.out.println("明文密码 : " + rawPassword);
        System.out.println("BCrypt哈希: " + hash);
        System.out.println("自验证结果: " + (verified ? "通过 ✓" : "失败 ✗（不应出现）"));
        System.out.println("========================================");
        System.out.println();
        System.out.println("SQL 用法示例：");
        System.out.println("INSERT INTO t_ops_user (id, username, password_hash, real_name, role, status,"
                + " create_time, update_time, deleted, version)");
        System.out.println("VALUES (1, 'admin', '" + hash + "', '超级管理员', 1, 1,"
                + " NOW(), NOW(), 0, 0);");

        if (!verified) {
            System.exit(1);
        }
    }
}
