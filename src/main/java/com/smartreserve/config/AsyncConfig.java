package com.smartreserve.config;

import com.smartreserve.common.constant.BizConstants;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.core.task.TaskDecorator;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步与定时任务线程池配置
 *
 * <p><b>职责</b>：为 {@code @Async} 与 {@code @Scheduled} 提供受控的线程池，
 * 避免使用默认实现带来的「线程无限增长」与「定时任务串行阻塞」问题。</p>
 *
 * <p><b>一、为什么必须显式配置线程池（不使用默认）</b></p>
 * <table border="1">
 *   <tr><th>问题</th><th>默认行为</th><th>显式配置后</th></tr>
 *   <tr><td>@Async 的默认执行器</td>
 *       <td>Spring Boot 2.1 前是 {@code SimpleAsyncTaskExecutor}，
 *           <b>每次调用都新建线程且不复用</b>，高并发下会创建成千上万线程直到 OOM</td>
 *       <td>使用有界队列 + 固定线程数的 {@code ThreadPoolTaskExecutor}</td></tr>
 *   <tr><td>@Scheduled 的默认调度器</td>
 *       <td>单线程。一个任务卡住，<b>其他所有定时任务都会被阻塞</b>
 *           （如「超时扫描」卡住会导致「库存对账」也不执行）</td>
 *       <td>设置 {@code poolSize > 1}，任务之间互不影响</td></tr>
 * </table>
 *
 * <p><b>二、线程池参数设计（为什么是这些数字）</b></p>
 * <table border="1">
 *   <tr><th>参数</th><th>取值</th><th>设计理由</th></tr>
 *   <tr><td>corePoolSize</td><td>CPU 核数 × 2</td>
 *       <td>本项目异步任务以 <b>IO 密集型</b>为主（写库、发消息、调 LLM），
 *           线程大部分时间在等待 IO，可以开得比核数多</td></tr>
 *   <tr><td>maxPoolSize</td><td>CPU 核数 × 4</td>
 *       <td>流量高峰时的上限。再大只会加剧上下文切换，吞吐反而下降</td></tr>
 *   <tr><td>queueCapacity</td><td>1000</td>
 *       <td><b>有界队列</b>。⚠️ 用无界队列（LinkedBlockingQueue 默认容量 Integer.MAX_VALUE）
 *           会导致 maximumPoolSize 完全失效 —— 队列永远不满，永远不扩容，
 *           最终任务在队列里堆积直到 OOM</td></tr>
 *   <tr><td>rejectedExecutionHandler</td><td>CallerRunsPolicy</td>
 *       <td>队列满时<b>由调用线程自己执行</b>。这是高并发场景下最合适的选择：
 *           它自动形成「背压（Back Pressure）」—— 提交者变慢，从而抑制流量涌入，
 *           而不是丢弃任务（AbortPolicy 会抛异常）或静默丢失（DiscardPolicy）</td></tr>
 *   <tr><td>keepAliveSeconds</td><td>60</td>
 *       <td>非核心线程空闲 60 秒后回收，避免流量回落后仍占用大量线程</td></tr>
 *   <tr><td>allowCoreThreadTimeOut</td><td>true</td>
 *       <td>允许核心线程也超时回收。学习项目流量低，可显著降低空闲资源占用</td></tr>
 * </table>
 *
 * <p><b>三、MDC 跨线程传递（本项目最容易被忽略的坑）</b></p>
 * <ul>
 *   <li>{@code MDC} 底层是 {@code ThreadLocal}，<b>不会自动传递到子线程</b>。</li>
 *   <li>若不处理，异步任务里打的日志会丢失 traceId，
 *       导致「HTTP 请求日志」与「异步任务日志」无法关联 —— 排查问题极其痛苦。</li>
 *   <li>解决方案：{@link MdcTaskDecorator} —— 在任务提交时捕获当前线程的 MDC 快照，
 *       在子线程执行前恢复，执行后清理。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code AsyncConfigurer}：Spring 提供的异步配置扩展点，
 *       可同时定制「执行器」与「未捕获异常处理器」。</li>
 *   <li>{@code TaskDecorator}：任务装饰器，在任务执行前后插入逻辑。
 *       除了 MDC 传递，还常用于「切换 ClassLoader」「设置安全上下文」等。</li>
 *   <li>⚠️ {@code @Async} 失效的三大经典原因：
 *       ① 同类内部方法调用（绕过代理）；② 方法非 public；
 *       ③ 返回类型不是 void 或 Future（无法接收结果）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Configuration
public class AsyncConfig implements AsyncConfigurer {

    /**
     * 可用处理器核数（用于计算线程池大小）
     */
    private static final int CPU_CORES = Runtime.getRuntime().availableProcessors();

    /**
     * 通用异步任务线程池。
     *
     * <p>使用场景：审计日志落库、站内信推送、统计更新等「不阻塞主链路」的动作。</p>
     *
     * <p>⚠️ {@code @Bean("taskExecutor")} 的方法名必须是 {@code taskExecutor}，
     * Spring 才会把它作为 {@code @Async} 的默认执行器。</p>
     *
     * @return 线程池执行器
     */
    @Bean("taskExecutor")
    public ThreadPoolTaskExecutor taskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        executor.setCorePoolSize(CPU_CORES * 2);
        executor.setMaxPoolSize(CPU_CORES * 4);
        executor.setQueueCapacity(1000);
        executor.setKeepAliveSeconds(60);
        executor.setAllowCoreThreadTimeOut(true);

        // 线程命名：便于 jstack 分析时快速定位线程归属
        executor.setThreadNamePrefix(BizConstants.ASYNC_THREAD_PREFIX);
        executor.setThreadFactory(new NamedThreadFactory(BizConstants.ASYNC_THREAD_PREFIX));

        // 背压策略：队列满时由调用线程执行，自动抑制流量涌入
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());

        // 关闭时等待任务完成（优雅停机），避免异步任务被强制中断导致数据不一致
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);

        // MDC 跨线程传递
        executor.setTaskDecorator(new MdcTaskDecorator());

        executor.initialize();
        log.info("[线程池] 通用异步线程池初始化完成：core={}, max={}, queue={}",
                executor.getCorePoolSize(), executor.getMaxPoolSize(), 1000);
        return executor;
    }

    /**
     * 定时任务调度线程池。
     *
     * <p><b>⚠️ 必须设置 poolSize > 1</b>：默认的定时任务调度器是<b>单线程</b>的，
     * 若「超时订单扫描」任务因数据库慢查询卡住 30 秒，
     * 同一时刻该执行的「库存对账」「统计聚合」都会被阻塞 ——
     * 这是生产环境中最常见的定时任务故障。</p>
     *
     * @return 定时任务调度器
     */
    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

        // 本项目有 4 类定时任务：超时扫描、库存对账、统计聚合、风控清理
        // 设为 4 保证它们可以并行执行，互不阻塞
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix(BizConstants.SCHEDULE_THREAD_PREFIX);
        scheduler.setThreadFactory(new NamedThreadFactory(BizConstants.SCHEDULE_THREAD_PREFIX));

        // 优雅停机：等待正在执行的任务完成
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);

        // 任务被拒绝时的处理（如停机期间）：直接抛出，由日志记录
        scheduler.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());

        // ⚠️ 关于 MDC 传递：ThreadPoolTaskScheduler 不提供 setTaskDecorator
        //    （该类是 ScheduledThreadPoolExecutor 的封装，任务包装方式不同）。
        //    因此定时任务的日志不会自动携带 HTTP 请求的 traceId ——
        //    这是可接受的：定时任务本就与用户请求无关联，日志中 traceId 显示为 "--"。
        //    若需要为定时任务追踪，应在任务入口自行生成并写入 MDC。

        log.info("[线程池] 定时任务调度器初始化完成：poolSize=4");
        return scheduler;
    }

    /**
     * 指定 {@code @Async} 使用的默认执行器。
     *
     * @return 异步执行器
     */
    @Override
    public Executor getAsyncExecutor() {
        return taskExecutor();
    }

    /**
     * 异步任务未捕获异常处理器。
     *
     * <p><b>为什么必须配置</b>：{@code @Async} 方法抛出的异常<b>不会</b>传播到调用方
     * （因为调用方早已返回），若不配置处理器，异常会被<b>静默吞掉</b> ——
     * 异步任务失败了却没有任何日志，问题永远发现不了。</p>
     *
     * @return 异常处理器
     */
    @Override
    public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
        return (throwable, method, params) ->
                log.error("[异步任务异常] method={}, params={}", method.getName(), params, throwable);
    }

    // ==================================================================================
    //  内部辅助类
    // ==================================================================================

    /**
     * 带命名规则的线程工厂。
     *
     * <p><b>为什么要自定义线程工厂</b>：默认线程名形如 {@code pool-1-thread-3}，
     * 在 {@code jstack} 输出中完全无法区分是哪个线程池的线程。
     * 命名后形如 {@code sr-async-12}，排查线程泄漏、死锁时效率天差地别。</p>
     *
     * <p>⚠️ 线程设为<b>非守护线程</b>（daemon=false）：守护线程在 JVM 退出时会被强制杀死，
     * 可能导致正在执行的异步任务被中断。配合优雅停机配置，
     * 让 JVM 等待任务完成后再退出。</p>
     */
    private static class NamedThreadFactory implements java.util.concurrent.ThreadFactory {

        private final String namePrefix;
        private final java.util.concurrent.atomic.AtomicInteger counter =
                new java.util.concurrent.atomic.AtomicInteger(1);

        NamedThreadFactory(String namePrefix) {
            this.namePrefix = namePrefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, namePrefix + counter.getAndIncrement());
            thread.setDaemon(false);
            // 未捕获异常兜底：避免线程因异常静默死亡
            thread.setUncaughtExceptionHandler((t, e) ->
                    log.error("[线程异常退出] thread={}", t.getName(), e));
            return thread;
        }
    }

    /**
     * MDC 上下文传递装饰器。
     *
     * <p><b>解决什么问题</b>：{@code MDC} 基于 {@code ThreadLocal}，
     * 异步任务的执行线程与请求线程不同，导致异步任务日志丢失 traceId。</p>
     *
     * <p><b>实现要点</b>：</p>
     * <ol>
     *   <li>在 {@code decorate} 方法（<b>提交任务的线程</b>中执行）捕获 MDC 快照。
     *       ⚠️ 必须在这里捕获，而不是在 {@code run()} 里 —— 后者已经在子线程了，
     *       此时父线程的 MDC 已经拿不到。</li>
     *   <li>在子线程执行前 {@code setContextMap} 恢复，执行后必须 {@code clear()}，
     *       否则线程池复用线程时会污染下一个任务。</li>
     * </ol>
     */
    private static class MdcTaskDecorator implements TaskDecorator {

        @Override
        public Runnable decorate(Runnable runnable) {
            // 捕获：在「提交任务的线程」中取得 MDC 快照
            java.util.Map<String, String> contextMap = MDC.getCopyOfContextMap();

            return () -> {
                try {
                    if (contextMap != null) {
                        MDC.setContextMap(contextMap);
                    }
                    runnable.run();
                } finally {
                    // 必须清理：线程池复用线程，不清理会污染下一个任务
                    MDC.clear();
                }
            };
        }
    }
}
