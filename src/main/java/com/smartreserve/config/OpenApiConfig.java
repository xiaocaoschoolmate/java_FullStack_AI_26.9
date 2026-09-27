package com.smartreserve.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 接口文档配置（OpenAPI 3 / springdoc）
 *
 * <p><b>职责</b>：定义 OpenAPI 文档元信息、接口分组、全局鉴权方案。</p>
 *
 * <p><b>一、为什么要做接口分组</b></p>
 * <ul>
 *   <li>项目有 3 类接口：C 端（{@code /api/**}）、运营端（{@code /api/admin/**}）、
 *       AI 客服（{@code /api/ai/**}）。全部堆在一个页面里会有上百个接口，难以查找。</li>
 *   <li>分组后 Swagger UI 顶部出现下拉切换，前端 / 运营 / 测试各看各的。</li>
 *   <li>面试加分点：体现「面向使用者的 API 设计意识」，而不只是把注解堆上去。</li>
 * </ul>
 *
 * <p><b>二、全局鉴权配置（Bearer Token）</b></p>
 * <ul>
 *   <li>配置后，Swagger UI 右上角出现「Authorize」按钮，
 *       填入 Token 后所有接口请求会自动带上 {@code Authorization} 头，
 *       无需手动逐个粘贴。</li>
 *   <li>{@code SecurityScheme.Type.HTTP} + {@code Scheme.BEARER} 是 JWT 的标准配置。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @Bean} 的条件装配</b>：本类使用 {@code @Configuration}，
 *       但接口文档在 {@code prod} 环境被 {@code springdoc.api-docs.enabled=false} 关闭，
 *       所以这些 Bean 在生产环境不会被创建（springdoc 的自动配置会跳过）。</li>
 *   <li><b>{@code GroupedOpenApi} 的 pathsToMatch</b>：基于 Ant 风格路径匹配。
 *       ⚠️ 顺序很重要 —— 更具体的分组（如 {@code /api/admin/**}）应放在更宽泛的分组之前，
 *       否则 {@code /api/**} 会把 admin 接口也吃掉（虽然 springdoc 允许重叠，但展示会重复）。</li>
 *   <li><b>⚠️ 生产安全</b>：Swagger UI 会暴露全部接口结构与参数，
 *       生产环境必须关闭（已在 {@code application-prod.yml} 中配置），
 *       或至少通过网关限制访问来源 IP。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Configuration
public class OpenApiConfig {

    /**
     * OpenAPI 文档元信息与全局鉴权方案。
     *
     * @return OpenAPI 配置对象
     */
    @Bean
    public OpenAPI smartReserveOpenApi() {
        // 鉴权方案名称（在 SecurityRequirement 中引用）
        final String securitySchemeName = "bearerAuth";

        return new OpenAPI()
                .info(new Info()
                        .title("AI智能客服 + 高并发预约双核平台 API")
                        .description("""
                                **双核能力说明**

                                1. **高并发预约**：Redis Lua 原子预扣 + 异步出票 + 状态机 CAS + 超时自动取消
                                2. **AI 智能客服**：RAG 检索增强生成，文档上传 → 分块向量化 → 向量召回 → LLM 回答

                                **响应约定**

                                - 所有接口返回统一结构 `Result<T>`，`code = 0` 表示成功
                                - 失败时 `message` 为面向用户的可读文案，`traceId` 用于问题排查
                                - 时间格式统一为 `yyyy-MM-dd HH:mm:ss`
                                - Long 类型 ID 序列化为字符串（防止前端 JS 精度丢失）
                                """)
                        .version("1.0.0")
                        .contact(new Contact()
                                .name("smart-reserve")
                                .email("dev@smartreserve.local"))
                        .license(new License()
                                .name("MIT License")
                                .url("https://opensource.org/licenses/MIT")))
                .components(new Components()
                        .addSecuritySchemes(securitySchemeName, new SecurityScheme()
                                .name(securitySchemeName)
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("登录接口返回的 Token，填入时无需手动加 'Bearer ' 前缀")))
                .addSecurityItem(new SecurityRequirement().addList(securitySchemeName));
    }

    /**
     * 分组一：AI 智能客服接口。
     *
     * <p>⚠️ 必须放在 {@code /api/**} 分组之前注册，否则会被后者先匹配。</p>
     *
     * @return 分组配置
     */
    @Bean
    public GroupedOpenApi aiApi() {
        return GroupedOpenApi.builder()
                .group("01-AI智能客服")
                .displayName("AI智能客服")
                .pathsToMatch("/api/ai/**")
                .build();
    }

    /**
     * 分组二：运营后台接口。
     *
     * @return 分组配置
     */
    @Bean
    public GroupedOpenApi adminApi() {
        return GroupedOpenApi.builder()
                .group("02-运营后台")
                .displayName("运营后台")
                .pathsToMatch("/api/admin/**")
                .build();
    }

    /**
     * 分组三：C 端用户接口。
     *
     * @return 分组配置
     */
    @Bean
    public GroupedOpenApi clientApi() {
        return GroupedOpenApi.builder()
                .group("03-C端用户")
                .displayName("C端用户")
                .pathsToMatch("/api/**")
                .pathsToExclude("/api/admin/**", "/api/ai/**")
                .build();
    }
}
