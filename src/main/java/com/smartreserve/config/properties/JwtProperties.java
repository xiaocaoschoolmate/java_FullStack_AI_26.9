package com.smartreserve.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * JWT 鉴权配置属性
 *
 * <p><b>职责</b>：绑定 {@code application.yml} 中 {@code biz.jwt.*} 的配置项。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @ConfigurationProperties} vs {@code @Value}</b>：
 *       <table border="1">
 *         <tr><th>维度</th><th>@Value</th><th>@ConfigurationProperties（本项目选它）</th></tr>
 *         <tr><td>批量绑定</td><td>❌ 每个字段写一次</td><td>✅ 一次绑定一个前缀下的所有字段</td></tr>
 *         <tr><td>松散绑定</td><td>❌ 只支持精确匹配</td>
 *             <td>✅ 支持 {@code expire-minutes} / {@code expireMinutes} / {@code EXPIRE_MINUTES} 多种写法</td></tr>
 *         <tr><td>复杂类型</td><td>❌ List / Map 支持差</td><td>✅ 原生支持 List、Map、嵌套对象</td></tr>
 *         <tr><td>IDE 提示</td><td>❌ 无</td>
 *             <td>✅ 配合 spring-boot-configuration-processor 可自动补全</td></tr>
 *         <tr><td>校验</td><td>❌ 需配合 @Validated</td><td>✅ 可配合 @Validated + JSR-380 注解</td></tr>
 *       </table></li>
 *   <li><b>为什么用 {@code @Component} 而不是 {@code @EnableConfigurationProperties}</b>：
 *       前者更简洁，适合「配置类就在本模块内」的场景；
 *       后者适合「配置类在公共模块、需要被多个应用引用」的场景。</li>
 *   <li>⚠️ <b>JWT 密钥长度要求</b>：HS256 算法要求密钥长度 ≥ 256 bit（32 字节）。
 *       密钥过短会让签名强度下降，部分库会直接抛异常。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Component
@ConfigurationProperties(prefix = "biz.jwt")
public class JwtProperties {

    /**
     * 签名密钥。
     * <p>⚠️ 生产环境必须通过 {@code JWT_SECRET} 环境变量注入，
     * 绝不能写在配置文件里提交到代码仓库。</p>
     */
    private String secret;

    /**
     * Token 有效期（分钟）。
     */
    private long expireMinutes = 120L;

    /**
     * 携带 Token 的请求头名称。
     */
    private String header = "Authorization";

    /**
     * Token 前缀（含末尾空格，方便直接拼接）。
     */
    private String prefix = "Bearer ";

    /**
     * 免登录路径白名单。
     * <p>⚠️ 白名单必须精确到路径，不要用 {@code /**} 通配符大范围放行 ——
     * 那是「忘记加鉴权」的常见原因。</p>
     */
    private List<String> whiteList = new ArrayList<>();

    /**
     * 获取「去掉前缀」后的 Token。
     *
     * <p>把「如何从请求头提取 Token」这个逻辑收敛到配置类，
     * 避免 Filter、Interceptor、工具类各写一份解析代码。</p>
     *
     * @param headerValue 请求头原始值
     * @return 纯 Token 字符串；格式不匹配时返回 null
     */
    public String extractToken(String headerValue) {
        if (headerValue == null || !headerValue.startsWith(prefix)) {
            return null;
        }
        return headerValue.substring(prefix.length()).trim();
    }

    /**
     * 判断请求路径是否在白名单内。
     *
     * @param requestUri 请求路径
     * @return true 表示免登录
     */
    public boolean isWhiteListed(String requestUri) {
        if (requestUri == null || whiteList == null) {
            return false;
        }
        return whiteList.stream().anyMatch(pattern -> {
            // 支持 Ant 风格的通配符：/api/auth/** 匹配 /api/auth/login
            String regex = pattern.replace("**", ".*").replace("*", "[^/]*");
            return requestUri.matches(regex);
        });
    }
}
