import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抢票接口压测器（JDK 21 单文件版，零依赖）。
 *
 * <p><b>为什么不用 JMeter 跑这份</b>：本机未安装 JMeter，而「不擅自下载安装」是项目约定。
 * 本工具用 JDK 21 的<b>虚拟线程</b>模拟并发用户，能力上等价于 JMeter 的线程组：
 * 同一时刻放行 N 个请求、记录每笔延迟与业务码、输出分位数统计。
 * 同目录另有 {@code smart-reserve-reservation.jmx}，装好 JMeter 后可用它复现同一场景。</p>
 *
 * <h2>用法</h2>
 * <pre>
 *   # 1) 准备用户：并发登录 count 个手机号，把 accessToken 写入文件（每行一个）
 *   java tools/loadtest/LoadTest.java prepare &lt;count&gt; &lt;tokensFile&gt;
 *
 *   # 2) 压测：concurrency 个并发用户各发 1 次抢票请求（总量 = concurrency）
 *   java tools/loadtest/LoadTest.java run &lt;tokensFile&gt; &lt;sessionId&gt; &lt;ticketTypeId&gt; &lt;concurrency&gt; &lt;outCsv&gt;
 * </pre>
 *
 * <p><b>⚠️ 结果解读约定（本工具刻意区分三类结果，避免把「设计内的拒绝」误读成故障）</b></p>
 * <table border="1">
 *   <tr><th>类别</th><th>含义</th></tr>
 *   <tr><td>{@code code=0}</td><td>抢票成功（真正扣到库存）</td></tr>
 *   <tr><td>业务拒绝</td><td>库存不足 / 限流 / 重复提交 / 限购 —— <b>预期内</b>，
 *       抢票场景下 1000 人抢 100 张票，必然有约 90% 拿不到票，这不是故障</td></tr>
 *   <tr><td>真实错误</td><td>HTTP 非 200、超时、连接失败、5xx —— 这才是需要优化的信号</td></tr>
 * </table>
 *
 * @author smart-reserve
 */
public class LoadTest {

    private static final String BASE = System.getProperty("base", "http://localhost:8080");
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*(-?\\d+)");
    private static final Pattern TOKEN = Pattern.compile("\"accessToken\"\\s*:\\s*\"([^\"]+)\"");
    private static final String DEFAULT_SMS_CODE = "123456";

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("用法: prepare <count> <tokensFile> | run <tokensFile> <sessionId> <ticketTypeId> <concurrency> <outCsv>");
            System.exit(2);
        }
        switch (args[0]) {
            case "prepare" -> prepare(Integer.parseInt(args[1]), Path.of(args[2]));
            case "run" -> run(Path.of(args[1]), args[2], args[3], Integer.parseInt(args[4]), Path.of(args[5]));
            default -> throw new IllegalArgumentException("未知模式: " + args[0]);
        }
    }

    // ==================================================================================
    //  一、准备阶段：并发登录，产出 token 列表
    // ==================================================================================

    private static void prepare(int count, Path tokensFile) throws Exception {
        System.out.printf("准备 %d 个用户（手机号 133%%08d，验证码 %s）...%n", count, DEFAULT_SMS_CODE);
        List<String> tokens = Collections.synchronizedList(new ArrayList<>(count));
        AtomicInteger failed = new AtomicInteger();

        long t0 = System.currentTimeMillis();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch done = new CountDownLatch(count);
            for (int i = 1; i <= count; i++) {
                final String mobile = String.format("133%08d", i);
                executor.submit(() -> {
                    try {
                        String body = "{\"mobile\":\"" + mobile + "\",\"verifyCode\":\"" + DEFAULT_SMS_CODE + "\"}";
                        HttpResponse<String> resp = send(post("/api/auth/login", body, null));
                        if (resp.statusCode() == 200 && codeOf(resp.body()) == 0) {
                            Matcher m = TOKEN.matcher(resp.body());
                            if (m.find()) {
                                tokens.add(m.group(1));
                                return;
                            }
                        }
                        failed.incrementAndGet();
                    } catch (Exception e) {
                        failed.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }

        Files.write(tokensFile, tokens);
        System.out.printf("完成：成功 %d / 失败 %d，耗时 %dms，token 写入 %s%n",
                tokens.size(), failed.get(), System.currentTimeMillis() - t0, tokensFile.toAbsolutePath());
    }

    // ==================================================================================
    //  二、压测阶段：N 个虚拟用户同时发车，各发 1 次抢票请求
    // ==================================================================================

    private static void run(Path tokensFile, String sessionId, String ticketTypeId,
                            int concurrency, Path outCsv) throws Exception {
        List<String> allTokens = Files.readAllLines(tokensFile);
        if (allTokens.size() < concurrency) {
            throw new IllegalArgumentException("token 不足：需要 " + concurrency + "，实际 " + allTokens.size());
        }
        List<String> tokens = allTokens.subList(0, concurrency);

        System.out.printf("压测开始：并发用户=%d，场次=%s，票种=%s，目标=%s%n", concurrency, sessionId, ticketTypeId, BASE);

        long[] latencyMicros = new long[concurrency];
        String[] resultCodes = new String[concurrency];
        Map<String, AtomicInteger> codeCounter = new ConcurrentHashMap<>();
        AtomicInteger realErrors = new AtomicInteger();
        AtomicInteger httpErrors = new AtomicInteger();

        // 预热：先发 1 个请求走通链路，避免把「类加载 / 连接建立」算进压测结果
        warmUp(tokens.get(0), sessionId, ticketTypeId);

        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(concurrency);
        AtomicLong wallStart = new AtomicLong();
        // ⚠️ 初值必须是 0：用 Long.MAX_VALUE 配 Math::max 会一直得到 MAX_VALUE（首版踩坑）
        AtomicLong wallEnd = new AtomicLong(0L);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < concurrency; i++) {
                final int idx = i;
                final String token = tokens.get(i);
                executor.submit(() -> {
                    try {
                        startGate.await();
                        String body = "{\"sessionId\":" + sessionId
                                + ",\"ticketTypeId\":" + ticketTypeId
                                + ",\"quantity\":1"
                                + ",\"requestId\":\"" + UUID.randomUUID().toString().replace("-", "") + "\"}";
                        long start = System.nanoTime();
                        HttpResponse<String> resp = send(post("/api/reservation/submit", body, token));
                        latencyMicros[idx] = (System.nanoTime() - start) / 1_000;
                        // ⚠️ 必须取 max（最后一个完成），取 min 会得到「第一个响应返回的时刻」，
                        //    算出的 QPS 会被严重高估（首版就踩了这个坑）
                        wallEnd.accumulateAndGet(System.nanoTime(), Math::max);

                        if (resp.statusCode() != 200) {
                            httpErrors.incrementAndGet();
                            resultCodes[idx] = "HTTP_" + resp.statusCode();
                        } else {
                            int code = codeOf(resp.body());
                            resultCodes[idx] = String.valueOf(code);
                            codeCounter.computeIfAbsent(String.valueOf(code), k -> new AtomicInteger()).incrementAndGet();
                        }
                    } catch (Exception e) {
                        realErrors.incrementAndGet();
                        resultCodes[idx] = "EX_" + e.getClass().getSimpleName();
                    } finally {
                        done.countDown();
                    }
                });
            }
            Thread.sleep(300);               // 等所有虚拟线程挂到 startGate 上
            wallStart.set(System.nanoTime());
            startGate.countDown();           // 同一瞬间放行，形成真实并发
            done.await();
        }

        long wallMillis = (wallEnd.get() - wallStart.get()) / 1_000_000;
        report(concurrency, latencyMicros, resultCodes, codeCounter, httpErrors.get(), realErrors.get(),
                wallMillis, outCsv);
    }

    /**
     * 预热：只打「读」接口，绝不碰 submit。
     *
     * <p>⚠️ <b>为什么不能拿 submit 预热</b>：抢票会真实扣减库存，
     * 预热用的请求会把 100 张票里的几张提前吃掉，
     * 导致「1000 人抢 100 张票」的口径被污染，且不可复现。
     * 而抢票测试本身是<b>有状态、一次性</b>的（库存扣完就没了），
     * 所以每一轮压测都必须配一个全新的 100 票场次 —— 见 README 压测章节。</p>
     */
    private static void warmUp(String token, String sessionId, String ticketTypeId) throws Exception {
        // 覆盖同一条链路上的读路径：Tomcat 线程池、JWT 拦截器、MyBatis、Redis 连接
        send(get("/api/session/detail/" + sessionId, token));
        send(get("/api/reservation/my?current=1&size=5", token));
        System.out.println("预热完成（只走读接口，不消耗库存）");
    }

    // ==================================================================================
    //  三、统计与输出
    // ==================================================================================

    private static void report(int concurrency, long[] latencyMicros, String[] resultCodes,
                               Map<String, AtomicInteger> codeCounter, int httpErrors, int realErrors,
                               long wallMillis, Path outCsv) throws IOException {
        long[] sorted = latencyMicros.clone();
        Arrays.sort(sorted);

        double qps = wallMillis == 0 ? 0 : concurrency * 1000.0 / wallMillis;
        int success = codeCounter.getOrDefault("0", new AtomicInteger()).get();

        System.out.println();
        System.out.println("========== 压测结果 ==========");
        System.out.printf("并发用户数        : %d%n", concurrency);
        System.out.printf("总请求数          : %d%n", concurrency);
        System.out.printf("总耗时(墙钟)      : %d ms%n", wallMillis);
        System.out.printf("吞吐量 QPS        : %.1f%n", qps);
        System.out.printf("抢票成功(code=0)  : %d  (%.1f%%)%n", success, success * 100.0 / concurrency);
        System.out.printf("HTTP 错误         : %d%n", httpErrors);
        System.out.printf("异常/超时         : %d%n", realErrors);
        System.out.println();
        System.out.printf("平均响应时间      : %.1f ms%n", avgMicros(latencyMicros) / 1000.0);
        System.out.printf("P50               : %.1f ms%n", percentile(sorted, 50) / 1000.0);
        System.out.printf("P90               : %.1f ms%n", percentile(sorted, 90) / 1000.0);
        System.out.printf("P95               : %.1f ms%n", percentile(sorted, 95) / 1000.0);
        System.out.printf("P99               : %.1f ms%n", percentile(sorted, 99) / 1000.0);
        System.out.printf("Max               : %.1f ms%n", sorted[sorted.length - 1] / 1000.0);
        System.out.println();
        System.out.println("业务码分布（关键：区分「设计内拒绝」与「真实错误」）:");
        codeCounter.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue().get(), a.getValue().get()))
                .forEach(e -> System.out.printf("   code=%-6s %6d  %s%n",
                        e.getKey(), e.getValue().get(), describeCode(e.getKey())));

        // 明细 CSV：便于二次分析（画图/算分布）
        StringBuilder csv = new StringBuilder("index,latency_ms,result_code\n");
        for (int i = 0; i < concurrency; i++) {
            csv.append(i).append(',')
                    .append(String.format(Locale.ROOT, "%.3f", latencyMicros[i] / 1000.0)).append(',')
                    .append(resultCodes[i] == null ? "UNKNOWN" : resultCodes[i]).append('\n');
        }
        Files.writeString(outCsv, csv.toString(), StandardCharsets.UTF_8);
        System.out.printf("%n明细已写入 %s%n", outCsv.toAbsolutePath());
    }

    private static String describeCode(String code) {
        return switch (code) {
            case "0" -> "抢票成功";
            case "20011" -> "库存不足（预期内）";
            case "20012" -> "库存未预热";
            case "20013" -> "Sentinel 限流拒绝";
            case "30007" -> "超出限购（预期内）";
            case "30008" -> "重复提交（幂等拦截）";
            case "30009" -> "操作过于频繁（@RateLimit）";
            default -> "其他业务码";
        };
    }

    private static double avgMicros(long[] values) {
        long sum = 0;
        for (long v : values) sum += v;
        return (double) sum / values.length;
    }

    private static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(idx, sorted.length - 1))];
    }

    private static int codeOf(String body) {
        Matcher m = CODE.matcher(body);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    // ==================================================================================
    //  HTTP 客户端（虚拟线程 + JDK 内置 HttpClient，无第三方依赖）
    // ==================================================================================

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private static HttpRequest get(String path, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(BASE + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return b.build();
    }

    private static HttpRequest post(String path, String json, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(BASE + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return b.build();
    }

    private static HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}