package com.smartreserve;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * AI智能客服 + 高并发预约双核平台 —— 应用启动类
 *
 * <p><b>职责</b>：作为 Spring Boot 应用的唯一入口，承载全局性注解开关。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ol>
 *   <li>{@code @SpringBootApplication} 是三个注解的复合体：
 *       <ul>
 *         <li>{@code @SpringBootConfiguration} —— 声明为配置类（本质是 @Configuration）</li>
 *         <li>{@code @EnableAutoConfiguration} —— 开启自动配置，根据 classpath 上的 jar
 *             决定装配哪些 Bean（这是 Spring Boot "约定优于配置" 的核心）</li>
 *         <li>{@code @ComponentScan} —— 扫描当前包及子包下的 @Component/@Service/@RestController</li>
 *       </ul>
 *       ⚠️ 因此启动类必须放在「最外层包」，否则子包外的 Bean 扫不到。</li>
 *
 *   <li>{@code @MapperScan} —— 批量注册 Mapper 接口为 Bean。
 *       不加它的话，每个 Mapper 都要写 {@code @Mapper}，容易漏。
 *       ⚠️ 知识点：MyBatis 的 Mapper 是「接口无实现类」，靠 JDK 动态代理在运行时生成实现，
 *       所以它不参与 @ComponentScan（没有实现类可扫），必须用 @MapperScan 或 @Mapper 显式声明。</li>
 *
 *   <li>{@code @EnableTransactionManagement} —— 开启注解式事务。
 *       Spring Boot 已通过 DataSourceTransactionManagerAutoConfiguration 自动开启，
 *       这里显式声明是为了「让代码自解释」，同时把事务代理模式固定为 CGLIB（默认 proxyTargetClass=true）。</li>
 *
 *   <li>{@code @EnableScheduling} —— 开启定时任务（@Scheduled）。
 *       本项目用它实现：超时订单兜底扫描、库存对账、统计预聚合。</li>
 *
 *   <li>{@code @EnableAsync} —— 开启异步方法（@Async）。
 *       本项目用它实现：审计日志异步落库、通知推送等「不阻塞主链路」的动作。</li>
 * </ol>
 *
 * <p><b>架构决策说明</b>：本项目采用「模块化单体」而非微服务。</p>
 * <ul>
 *   <li>理由：单机即可讲清高并发（Redis 预扣 + MQ 削峰）与一致性（Outbox + 幂等）的全部取舍；</li>
 *   <li>拆微服务只会引入注册中心、配置中心、链路追踪等「与业务无关的运维复杂度」；</li>
 *   <li>但包结构按业务域划分（reservation / ai / ops），保留了未来拆分的边界。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@SpringBootApplication
@MapperScan(basePackages = "com.smartreserve.mapper")
@EnableTransactionManagement
@EnableScheduling
@EnableAsync
public class SmartReserveApplication {

    public static void main(String[] args) {
        SpringApplication.run(SmartReserveApplication.class, args);
    }
}
