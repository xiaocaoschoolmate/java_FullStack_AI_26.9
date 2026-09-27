package com.smartreserve.sentinel.config;

import com.alibaba.csp.sentinel.adapter.gateway.common.SentinelGatewayConstants;
import com.alibaba.csp.sentinel.adapter.gateway.common.api.ApiDefinition;
import com.alibaba.csp.sentinel.adapter.gateway.common.api.ApiPathPredicateItem;
import com.alibaba.csp.sentinel.adapter.gateway.common.api.GatewayApiDefinitionManager;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayFlowRule;
import com.alibaba.csp.sentinel.adapter.gateway.common.rule.GatewayRuleManager;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;

import javax.annotation.PostConstruct;
import java.util.HashSet;
import java.util.Set;

/**
 * Sentinel 限流规则配置
 *
 * 配置层级：
 *   1. Gateway 层（网关限流）—— 保护整个后端集群
 *   2. Service 层（服务限流）—— 保护单个服务实例
 *   3. 接口层（方法限流）—— 保护单个接口
 *
 * 规则来源（优先级从高到低）：
 *   1. Nacos 动态配置（生产环境推荐，热更新）
 *   2. 代码硬编码（本文件，开发环境快速验证）
 *   3. Sentinel 控制台临时推送（紧急止损）
 */
@Slf4j
@Configuration
public class SentinelRuleConfig {

    /**
     * 初始化所有限流规则
     */
    @PostConstruct
    public void initRules() {
        initGatewayFlowRules();      // 网关层限流
        initServiceFlowRules();      // 服务层限流
        initDegradeRules();          // 熔断降级规则
        log.info("[Sentinel] 所有限流/熔断规则加载完成");
    }

    // ============================================================
    // 一、Gateway 层限流规则（保护整个后端集群）
    // ============================================================

    private void initGatewayFlowRules() {
        Set<GatewayFlowRule> rules = new HashSet<>();

        // ---------- 1.1 预约接口限流（ ticket-service ） ----------
        // 场景：演唱会开票时，余票查询接口会被疯狂刷新
        // 策略：QPS 限流 + 排队等待（用户体验友好）
        rules.add(new GatewayFlowRule("ticket-service-route")
                // 资源名称（对应路由 ID）
                .setResourceMode(SentinelGatewayConstants.RESOURCE_MODE_ROUTE_ID)
                // 限流阈值：每秒 1000 请求
                .setCount(1000)
                // 时间窗口：1 秒
                .setIntervalSec(1)
                // 控制行为：0=快速失败, 1=WarmUp, 2=匀速排队
                .setControlBehavior(RuleConstant.CONTROL_BEHAVIOR_WARM_UP)
                // WarmUp 预热时间（秒）：从阈值/3 逐步提升到阈值，防止冷启动压垮
                .setWarmUpPeriodSec(10)
                // 突发流量额外容忍的数量
                .setBurst(100)
        );

        // ---------- 1.2 订单创建接口限流（ order-service ） ----------
        // 场景：防止黄牛脚本高频刷单
        // 策略：更严格的 QPS 限流 + 快速失败
        rules.add(new GatewayFlowRule("order-service-route")
                .setResourceMode(SentinelGatewayConstants.RESOURCE_MODE_ROUTE_ID)
                .setCount(200)              // 每秒 200 单（根据实际压测调整）
                .setIntervalSec(1)
                .setControlBehavior(RuleConstant.CONTROL_BEHAVIOR_DEFAULT)
                // 按请求参数限流：按 userId 维度（每个用户独立计数）
                .setParamItem(new GatewayFlowRule().setParamItem(
                        new GatewayFlowRule.ParamItem()
                                .setParseStrategy(SentinelGatewayConstants.PARAM_PARSE_STRATEGY_HEADER)
                                .setFieldName("X-User-Id")   // 从网关透传的用户ID
                ))
        );

        // ---------- 1.3 AI 问答接口限流（ customer-service ） ----------
        // 场景：LLM 调用成本高（按 token 计费），且响应慢（1~5秒）
        // 策略：线程数限流（限制并发数，而非 QPS）
        rules.add(new GatewayFlowRule("customer-service-route")
                .setResourceMode(SentinelGatewayConstants.RESOURCE_MODE_ROUTE_ID)
                .setCount(50)               // 最大并发线程数 50
                .setIntervalSec(1)
                // 线程数模式：限制同时处理的请求数（适合慢接口）
                .setGrade(RuleConstant.FLOW_GRADE_THREAD)
        );

        // ---------- 1.4 全局 IP 限流（防刷） ----------
        // 场景：单个 IP 高频请求（爬虫、攻击）
        // 策略：按 IP 维度限流
        rules.add(new GatewayFlowRule("global-ip-limit")
                .setResourceMode(SentinelGatewayConstants.RESOURCE_MODE_CUSTOM_API_NAME)
                .setCount(100)              // 单个 IP 每秒 100 请求
                .setIntervalSec(1)
                .setParamItem(new GatewayFlowRule().setParamItem(
                        new GatewayFlowRule.ParamItem()
                                .setParseStrategy(SentinelGatewayConstants.PARAM_PARSE_STRATEGY_CLIENT_IP)
                ))
        );

        GatewayRuleManager.loadRules(rules);
        log.info("[Sentinel] Gateway 层限流规则加载完成，共 {} 条", rules.size());
    }

    // ============================================================
    // 二、Service 层限流规则（保护单个服务实例）
    // ============================================================

    private void initServiceFlowRules() {
        Set<FlowRule> rules = new HashSet<>();

        // ---------- 2.1 票务服务：余票查询接口 ----------
        // 场景：热门场次余票查询 QPS 极高
        // 策略：QPS 限流 + 本地缓存兜底
        rules.add(new FlowRule("queryStock")
                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                .setCount(500)              // 单机每秒 500
                .setControlBehavior(RuleConstant.CONTROL_BEHAVIOR_DEFAULT)
        );

        // ---------- 2.2 订单服务：创建订单接口 ----------
        // 场景：高并发下数据库连接池可能被打满
        // 策略：线程数限流（保护数据库连接）
        rules.add(new FlowRule("createOrder")
                .setGrade(RuleConstant.FLOW_GRADE_THREAD)
                .setCount(30)               // 单机最大并发 30
        );

        // ---------- 2.3 客服服务：AI 问答接口 ----------
        // 场景：LLM 服务有频率限制（429）
        // 策略：匀速排队（平滑请求，避免突刺）
        rules.add(new FlowRule("aiChat")
                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                .setCount(20)               // 单机每秒 20 请求
                .setControlBehavior(RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER)
                .setMaxQueueingTimeMs(5000) // 最大排队等待 5 秒
        );

        // ---------- 2.4 客服服务：文档向量化接口 ----------
        // 场景：Embedding 调用耗时且昂贵
        // 策略：非常严格的限流
        rules.add(new FlowRule("documentVectorize")
                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                .setCount(5)                // 单机每秒 5 请求
        );

        FlowRuleManager.loadRules(rules);
        log.info("[Sentinel] Service 层限流规则加载完成，共 {} 条", rules.size());
    }

    // ============================================================
    // 三、熔断降级规则（防止雪崩）
    // ============================================================

    private void initDegradeRules() {
        Set<DegradeRule> rules = new HashSet<>();

        // ---------- 3.1 票务服务熔断 ----------
        // 场景：数据库连接池耗尽，查询全部超时
        // 策略：慢调用比例熔断
        rules.add(new DegradeRule("ticket-service-route")
                // 熔断策略：慢调用比例
                .setGrade(CircuitBreakerStrategy.SLOW_REQUEST_RATIO.getType())
                // 慢调用阈值（响应时间 > 500ms 视为慢调用）
                .setSlowRatioThreshold(500)
                // 慢调用比例 > 50% 触发熔断
                .setCount(0.5)
                // 统计时间窗口（秒）
                .setTimeWindow(10)
                // 最小请求数（低于此值不熔断）
                .setMinRequestAmount(20)
                // 熔断持续时间（秒）
                .setStatIntervalMs(30 * 1000)
        );

        // ---------- 3.2 客服服务熔断（LLM 服务异常） ----------
        // 场景：智谱 AI 服务 429/500 频繁报错
        // 策略：异常比例熔断
        rules.add(new DegradeRule("customer-service-route")
                // 熔断策略：异常比例
                .setGrade(CircuitBreakerStrategy.ERROR_RATIO.getType())
                // 异常比例 > 30% 触发熔断
                .setCount(0.3)
                // 统计时间窗口
                .setTimeWindow(10)
                // 最小请求数
                .setMinRequestAmount(10)
                // 熔断后进入 HALF_OPEN 状态的探测请求数
                .setStatIntervalMs(60 * 1000)
        );

        // ---------- 3.3 订单服务熔断（支付接口异常） ----------
        // 场景：第三方支付接口不稳定
        // 策略：异常数熔断（绝对数量）
        rules.add(new DegradeRule("payOrder")
                // 熔断策略：异常数
                .setGrade(CircuitBreakerStrategy.ERROR_COUNT.getType())
                // 10 秒内异常数 > 5 触发熔断
                .setCount(5)
                .setTimeWindow(10)
                .setMinRequestAmount(10)
                .setStatIntervalMs(60 * 1000)
        );

        DegradeRuleManager.loadRules(rules);
        log.info("[Sentinel] 熔断降级规则加载完成，共 {} 条", rules.size());
    }
}
