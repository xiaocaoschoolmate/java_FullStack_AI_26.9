package com.smartreserve.common.util;

import com.smartreserve.common.constant.BizConstants;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StringUtils;

/**
 * 客户端 IP 获取工具
 *
 * <p><b>职责</b>：从 HTTP 请求中解析出「客户端真实 IP」，供限流、风控、审计日志使用。</p>
 *
 * <p><b>一、⚠️ 为什么不能直接用 {@code request.getRemoteAddr()}</b></p>
 * <table border="1">
 *   <tr><th>部署形态</th><th>{@code getRemoteAddr()} 返回什么</th></tr>
 *   <tr><td>直接暴露（无代理）</td><td>✅ 客户端真实 IP</td></tr>
 *   <tr><td>经 Nginx 反向代理</td><td>❌ <b>Nginx 的 IP</b>（通常是 127.0.0.1 或内网 IP）</td></tr>
 *   <tr><td>经 CDN + Nginx</td><td>❌ 最后一跳代理的 IP</td></tr>
 * </table>
 * <p>后果：所有用户的 IP 都一样 → IP 限流失效 → 黄牛用一台机器就能刷爆全站；
 * 审计日志里的 IP 全是 127.0.0.1 → 出事故时无法溯源。</p>
 *
 * <p><b>二、三个代理头字段的区别</b></p>
 * <table border="1">
 *   <tr><th>字段</th><th>含义</th><th>可靠性</th></tr>
 *   <tr><td>{@code X-Forwarded-For}</td>
 *       <td>「客户端IP, 代理1IP, 代理2IP, ...」——逐跳追加</td>
 *       <td>⚠️ 客户端可以伪造最前面的部分</td></tr>
 *   <tr><td>{@code X-Real-IP}</td>
 *       <td>Nginx 配置 {@code proxy_set_header X-Real-IP $remote_addr} 写入的单个 IP</td>
 *       <td>✅ 相对可靠（由我们自己的 Nginx 覆盖写入）</td></tr>
 *   <tr><td>{@code Proxy-Client-IP} / {@code WL-Proxy-Client-IP}</td>
 *       <td>WebLogic 等容器的历史遗留字段</td>
 *       <td>兼容用</td></tr>
 * </table>
 *
 * <p><b>三、⚠️ 取值顺序与安全前提</b></p>
 * <ol>
 *   <li>优先取 {@code X-Real-IP}（我们自己的 Nginx 写入的，最可信）。</li>
 *   <li>其次取 {@code X-Forwarded-For} 的<b>第一个非 unknown 值</b>。</li>
 *   <li>最后兜底 {@code getRemoteAddr()}。</li>
 * </ol>
 * <p><b>安全前提</b>：Nginx 必须用 {@code proxy_set_header} <b>覆盖</b>而不是追加
 * 这些头，否则客户端可以自己伪造 {@code X-Real-IP} 来绕过 IP 限流。
 * 配置示例：</p>
 * <pre>
 *   proxy_set_header X-Real-IP        $remote_addr;
 *   proxy_set_header X-Forwarded-For  $proxy_add_x_forwarded_for;
 * </pre>
 * <p>⚠️ 更进一步：生产环境应在最外层网关直接<b>丢弃</b>客户端传来的这些头，
 * 只保留自己写入的值。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code X-Forwarded-For} 是<b>逗号分隔的列表</b>，
 *       直接取整个字符串会让限流 Key 变成「IP列表」，
 *       同一个用户经过不同跳数的代理会得到不同的 Key → 限流失效。</li>
 *   <li>IPv6 地址最长 45 字符（如 {@code 2001:0db8:85a3::8a2e:0370:7334}），
 *       所以数据库的 ip 字段用 {@code VARCHAR(45)} 而非 {@code VARCHAR(15)}。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public final class IpUtil {

    private IpUtil() {
        throw new UnsupportedOperationException("工具类禁止实例化");
    }

    /**
     * 无法解析时的兜底值
     */
    private static final String UNKNOWN = "unknown";

    /**
     * 本机回环地址
     */
    private static final String LOCALHOST_V4 = "127.0.0.1";
    private static final String LOCALHOST_V6 = "0:0:0:0:0:0:0:1";

    /**
     * 获取客户端真实 IP。
     *
     * @param request HTTP 请求
     * @return 客户端 IP，无法解析时返回 {@code "unknown"}
     */
    public static String getClientIp(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN;
        }

        // ① 优先 X-Real-IP（我们自己的 Nginx 覆盖写入，最可信）
        String ip = request.getHeader(BizConstants.HEADER_REAL_IP);
        if (isValid(ip)) {
            return normalize(ip);
        }

        // ② 其次 X-Forwarded-For（取第一个有效值）
        ip = request.getHeader(BizConstants.HEADER_FORWARDED_FOR);
        if (isValid(ip)) {
            // ⚠️ 这是逗号分隔的列表，必须切分后取第一个
            int commaIndex = ip.indexOf(',');
            String first = commaIndex > 0 ? ip.substring(0, commaIndex) : ip;
            if (isValid(first)) {
                return normalize(first);
            }
        }

        // ③ 兼容其他代理头
        ip = request.getHeader("Proxy-Client-IP");
        if (isValid(ip)) {
            return normalize(ip);
        }
        ip = request.getHeader("WL-Proxy-Client-IP");
        if (isValid(ip)) {
            return normalize(ip);
        }

        // ④ 兜底：直连场景下这才是真实 IP
        return normalize(request.getRemoteAddr());
    }

    /**
     * 判断 IP 字符串是否有效（非空、非 unknown、长度合理）。
     *
     * @param ip IP 字符串
     * @return true 表示有效
     */
    private static boolean isValid(String ip) {
        if (!StringUtils.hasText(ip)) {
            return false;
        }
        String trimmed = ip.trim();
        if (UNKNOWN.equalsIgnoreCase(trimmed)) {
            return false;
        }
        // IPv6 最长 45 字符，超过必然是伪造的
        return trimmed.length() <= 45;
    }

    /**
     * 规范化 IP：去空格、IPv6 回环地址转成 IPv4 回环。
     *
     * <p><b>为什么要做这个转换</b>：本地开发时 {@code getRemoteAddr()} 可能返回
     * {@code 0:0:0:0:0:0:0:1}（IPv6 的 localhost），
     * 而开发者习惯看 {@code 127.0.0.1}。统一转换后日志更易读，
     * 也让「本地 IP 白名单」只需配一个值。</p>
     *
     * @param ip IP 字符串
     * @return 规范化后的 IP
     */
    private static String normalize(String ip) {
        if (ip == null) {
            return UNKNOWN;
        }
        String trimmed = ip.trim();
        if (LOCALHOST_V6.equals(trimmed)) {
            return LOCALHOST_V4;
        }
        return trimmed;
    }
}
