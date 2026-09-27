package com.smartreserve.config;

import com.alibaba.csp.sentinel.annotation.aspectj.SentinelResourceAspect;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.smartreserve.config.properties.ReservationProperties;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * Sentinel 流量防护配置
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   HTTP 请求
 *     ↓
 *   TraceIdFilter → AuthInterceptor → RateLimitAspect
 *     ↓
 *   【Sentinel】@SentinelResource 包裹的方法 ← 本配置定义的规则在这里生效
 *     ├─ 通过 → 执行业务
 *     └─ 被限流/熔断 → 调用 blockHandler / fallback
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>滑动窗口 vs 固定窗口（Sentinel 的核心优势）</b>
 *       <pre>
 *   固定窗口（本项目 @RateLimit 的实现）的问题：
 *     限流 100 QPS，窗口 1 秒
 *     第 0.95 秒：来 100 个请求 → 全部通过（窗口 A 的配额）
 *     第 1.05 秒：来 100 个请求 → 全部通过（窗口 B 的配额）
 *     → 200ms 内实际通过 200 个，是阈值的 2 倍（临界突刺）

 *   Sentinel 的滑动窗口：
 *     把 1 秒切成 2 个 500ms 的格子（可通过 sampleCount 调整）
 *     统计「最近 2 个格子」的通过总数
 *     第 0.95~1.05 秒跨越了格子边界，两个格子都会被统计
 *     → 突刺被平滑掉
 *       </pre>
 *       <b>本质区别</b>：固定窗口的「窗口起点」是固定的（整秒对齐），
 *       滑动窗口的「窗口起点」跟着当前时间滑动。</li>
 *
 *   <li><b>@SentinelResource 的工作机制</b>：
 *       <pre>
 *   SentinelResourceAspect 拦截方法
 *     ↓
 *   SphU.entry(resourceName, entryType)   ← 向 Sentinel 申请「通行证」
 *     ├─ 通过 → 执行原方法，退出时记录 RT（响应时间）与成功/异常
 *     └─ 被限流 → 抛 BlockException → 切面调用 blockHandler 指定的方法
 *       </pre>
 *       ⚠️ <b>{@code blockHandler} 与 {@code fallback} 的区别</b>：
 *       <br>· {@code blockHandler}：只处理 <b>BlockException</b>（限流、熔断触发）
 *       <br>· {@code fallback}：处理<b>业务异常</b>（原方法抛出的其他异常）
 *       <br>两者可以同时配置，处理不同场景。</li>
 *
 *   <li><b>⚠️ 规则加载时机</b>：
 *       <pre>
 *   FlowRuleManager.loadRules(rules) 必须在【业务方法被调用之前】执行。
 *   若放在 @PostConstruct 里：Bean 初始化时加载，早于任何请求 → ✅ 正确
 *   若放在 @EventListener(ApplicationReadyEvent)：应用完全启动后加载
 *       → ⚠️ 启动瞬间的请求会「无规则可依」，Sentinel 默认放行
 *       </pre>
 *       本项目用 {@code @PostConstruct}，保证「第一个请求到达时规则已就绪」。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>Sentinel 规则未加载</td>
 *       <td>⚠️ Sentinel 默认<b>放行</b>（fail-open）。
 *           这与 @RateLimit 的策略一致 —— 限流组件故障不应升级为全站故障</td></tr>
 *   <tr><td>blockHandler 方法签名不匹配</td>
 *       <td>⚠️ 必须与原方法<b>参数列表完全一致</b>，末尾额外加一个
 *           {@code BlockException} 参数，且返回类型相同、必须是 {@code public static} 或
 *           {@code public}（同类的非静态方法）。签名不对会抛
 *           {@code NoSuchMethodException}，且只在<b>触发限流时</b>才暴露 —— 极难发现</td></tr>
 *   <tr><td>控制台改了规则但未生效</td>
 *       <td>控制台的规则默认<b>只存在内存中</b>，应用重启即丢失。
 *           要持久化必须接入 Nacos / ZooKeeper 等配置中心
 *           （Sentinel 提供 {@code sentinel-datasource-nacos} 扩展）。
 *           本项目用代码写死规则，重启后规则依然存在 —— 对学习项目更可靠</td></tr>
 *   <tr><td>阈值设为 0</td>
 *       <td>Sentinel 中 {@code count=0} 表示<b>全部拒绝</b>（不是不限流！）。
 *           这与 @RateLimit 的处理相反，配置时要特别注意</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题的是「单机阈值」与「集群总量」的错配</b>。
 *       Sentinel 默认是<b>单机限流</b>：配置 1000 QPS 意味着「每个实例 1000 QPS」。
 *       若部署了 10 个实例，集群总入口就是 10000 QPS ——
 *       而下游数据库可能只能承受 2000 QPS。
 *       <b>应对</b>：① 用 Sentinel 的集群流控模式（需部署 token server）；
 *       ② 或把单机阈值按实例数下调（简单但扩容时要改配置）。</li>
 *   <li><b>其次是滑动窗口的统计开销</b>。
 *       Sentinel 为每个资源维护滑动窗口的统计数组，
 *       资源数 × 窗口格数 会占用内存。
 *       本项目的资源数很少（几个接口），不是问题；
 *       但若为每个 userId 建一个资源（热点参数限流），内存会显著上涨。
 *       <b>应对</b>：热点参数限流要限制参数值的数量上限。</li>
 *   <li><b>再次是 Dashboard 的连接数</b>。
 *       每个应用实例都会与控制台建立长连接并定时上报指标。
 *       实例数扩大 10 倍后，控制台会成为单点瓶颈。
 *       <b>应对</b>：控制台只用于「配置下发 + 观测」，不要用于「实时决策」；
 *       规则应该通过配置中心下发到应用本地，由应用自己判断。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class SentinelConfig {

    private final ReservationProperties reservationProperties;

    /**
     * 资源名：抢票接口。
     * <p>⚠️ 建议定义为常量而非字符串字面量，避免「注解里写错资源名、
     * 规则配到另一个资源上」这种极难排查的问题。</p>
     */
    public static final String RESOURCE_RESERVATION_SUBMIT = "reservation:submit";

    /**
     * 资源名：发送验证码。
     */
    public static final String RESOURCE_AUTH_SEND_CODE = "auth:send-code";

    /**
     * 注册 {@code @SentinelResource} 的切面。
     *
     * <p><b>⚠️ 为什么必须手动注册</b>：
     * {@code sentinel-annotation-aspectj} 只提供了 {@code SentinelResourceAspect} 类，
     * 没有 Spring Boot 自动配置。若不手动注册为 Bean，
     * {@code @SentinelResource} 注解会被<b>完全忽略</b> ——
     * 表现为「注解加了、规则配了，但限流完全不生效」，且没有任何报错。</p>
     *
     * <p>这是「不用 Spring Cloud Starter」的代价，也是理解 Spring AOP 的好机会：
     * <b>注解本身不会做任何事，必须有切面去解读它。</b></p>
     *
     * @return Sentinel 资源切面
     */
    @Bean
    public SentinelResourceAspect sentinelResourceAspect() {
        return new SentinelResourceAspect();
    }

    /**
     * 初始化限流与熔断规则。
     *
     * <p>用 {@code @PostConstruct} 保证「第一个请求到达时规则已就绪」。</p>
     */
    @PostConstruct
    public void initRules() {
        loadFlowRules();
        loadDegradeRules();
    }

    /**
     * 加载限流规则。
     *
     * <p><b>规则参数说明</b>：</p>
     * <table border="1">
     *   <tr><th>参数</th><th>含义</th><th>本项目取值与理由</th></tr>
     *   <tr><td>{@code grade}</td><td>阈值类型</td>
     *       <td>{@code QPS}：按每秒请求数限流。
     *           <br>另一种是 {@code THREAD}：按并发线程数限流，
     *           适合「下游响应慢导致线程堆积」的场景</td></tr>
     *   <tr><td>{@code count}</td><td>阈值</td>
     *       <td>抢票接口取「单用户限流值 × 20」——
     *           因为 Sentinel 是单机总量限流，
     *           要留出「多人同时抢票」的空间</td></tr>
     *   <tr><td>{@code controlBehavior}</td><td>流控行为</td>
     *       <td>{@code REJECT}（快速失败）：超阈值直接拒绝。
     *           <br>另有 {@code WARM_UP}（冷启动预热，适合「久未访问后突然放量」）和
     *           {@code RATE_LIMITER}（匀速排队，适合「下游处理能力固定」）</td></tr>
     *   <tr><td>{@code strategy}</td><td>流控模式</td>
     *       <td>{@code DIRECT}（直接）：只按本资源统计。
     *           <br>另有 {@code ASSOCIATE}（关联，A 超限则限 B）和
     *           {@code CHAIN}（链路，只统计从某入口进来的流量）</td></tr>
     * </table>
     */
    private void loadFlowRules() {
        List<FlowRule> rules = new ArrayList<>();

        // ---------- 规则一：抢票接口（核心链路，阈值放宽但要挡住脚本） ----------
        FlowRule submitRule = new FlowRule();
        submitRule.setResource(RESOURCE_RESERVATION_SUBMIT);
        submitRule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        // 单机 QPS 上限。
        // ⚠️ 为什么是「单用户限流值 × 20」：Sentinel 是【单机总量】限流，
        //    要留出「多个用户同时抢票」的空间，不能直接套用单用户阈值。
        //    真实阈值必须来自压测，这里给一个保守估算值。
        int submitQps = Math.max(100, reservationProperties.getRateLimitPerUserPerSecond() * 20);
        submitRule.setCount(submitQps);
        // 快速失败：超阈值立刻拒绝，不排队（抢票场景下「排队」没有意义 ——
        // 排队 10 秒后用户抢到的票可能已经卖完了）
        submitRule.setControlBehavior(RuleConstant.CONTROL_BEHAVIOR_DEFAULT);
        rules.add(submitRule);

        // ---------- 规则二：发送验证码（保护短信账户余额） ----------
        FlowRule codeRule = new FlowRule();
        codeRule.setResource(RESOURCE_AUTH_SEND_CODE);
        codeRule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        // 验证码是「钱」，阈值要保守
        codeRule.setCount(100);
        codeRule.setControlBehavior(RuleConstant.CONTROL_BEHAVIOR_DEFAULT);
        rules.add(codeRule);

        FlowRuleManager.loadRules(rules);
        log.info("[Sentinel] 限流规则已加载：{} 条（抢票 {} QPS，验证码 100 QPS）",
                rules.size(), submitQps);
    }

    /**
     * 加载熔断降级规则。
     *
     * <p><b>熔断与限流的区别（面试常考）</b>：</p>
     * <table border="1">
     *   <tr><th>维度</th><th>限流（FlowRule）</th><th>熔断（DegradeRule）</th></tr>
     *   <tr><td>触发条件</td><td>流量超过阈值</td><td>被调用方<b>错误率/慢调用</b>超过阈值</td></tr>
     *   <tr><td>保护对象</td><td>保护<b>自己</b>不被流量打垮</td>
     *       <td>保护<b>自己</b>不被下游拖垮（避免线程全部阻塞在等待下游）</td></tr>
     *   <tr><td>恢复方式</td><td>流量降下来自动恢复</td>
     *       <td>进入「半开状态」，放少量请求试探，成功才恢复</td></tr>
     * </table>
     * <p><b>本项目的熔断场景</b>：调用大模型 API 生成回答时，
     * 若 LLM 服务响应变慢（如 5 秒超时），线程会被大量占用，
     * 进而拖垮整个 AI 模块 —— 此时熔断能让请求快速失败，返回兜底话术。</p>
     */
    private void loadDegradeRules() {
        List<DegradeRule> rules = new ArrayList<>();

        // ---------- 规则：AI 问答接口熔断（保护 LLM 调用） ----------
        DegradeRule aiRule = new DegradeRule();
        aiRule.setResource("ai:chat");
        // 熔断策略：慢调用比例（配合下面的 slowRatioThreshold 使用）
        // ⚠️ 注意 Sentinel 的三个熔断 grade：
        //   DEGRADE_GRADE_RT              —— 平均 RT 超阈值（或慢调用比例超阈值）
        //   DEGRADE_GRADE_EXCEPTION_RATIO —— 异常比例超阈值
        //   DEGRADE_GRADE_EXCEPTION_COUNT —— 异常数超阈值
        aiRule.setGrade(RuleConstant.DEGRADE_GRADE_RT);
        // 慢调用阈值：超过 3000ms 视为慢调用
        aiRule.setCount(3000);
        // 慢调用比例阈值：50% 的请求是慢调用就熔断
        aiRule.setSlowRatioThreshold(0.5);
        // 统计窗口：10 秒
        aiRule.setStatIntervalMs(10_000);
        // 最小请求数：至少 10 个请求才统计（避免样本太少导致误熔断）
        aiRule.setMinRequestAmount(10);
        // 熔断时长：30 秒后进入半开状态
        aiRule.setTimeWindow(30);
        rules.add(aiRule);

        DegradeRuleManager.loadRules(rules);
        log.info("[Sentinel] 熔断规则已加载：{} 条（AI 问答：慢调用比例 > 50% 则熔断 30s）", rules.size());
    }
}
