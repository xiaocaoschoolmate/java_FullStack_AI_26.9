package com.smartreserve.common.constant;

/**
 * Redis Key 常量与命名规范
 *
 * <p><b>职责</b>：集中定义所有 Redis Key 模板，杜绝在业务代码里手写字符串拼接。</p>
 *
 * <p><b>一、命名规范（必须遵守）</b></p>
 * <pre>
 *   格式：{业务域}:{实体}:{标识}[:{子标识}]
 *   示例：stock:session:1001:ticket:2001
 *
 *   规则：
 *     1. 全部小写，用冒号分隔层级（Redis 客户端工具会按冒号折叠成树形结构，便于运维查看）
 *     2. 业务域前缀固定（stock / quota / idem / lock / waitlist / session / ai / stat）
 *     3. 标识部分用业务主键，不用自增 ID 之外的随机值
 *     4. ⚠️ 禁止在 Key 里使用中文、空格、特殊字符
 * </pre>
 *
 * <p><b>二、为什么每个 Key 都必须设置 TTL（最重要的运维原则）</b></p>
 * <ul>
 *   <li>Redis 是内存数据库，<b>没有 TTL 的 Key 就是内存泄漏</b>。</li>
 *   <li>本项目 Redis 配置为 {@code maxmemory-policy noeviction}（不淘汰数据）。
 *       这是刻意的选择：抢票库存被淘汰会导致超卖，宁可写入失败也不能丢库存。
 *       代价是「必须自己保证每个 Key 都会过期」，否则内存写满后全站不可用。</li>
 *   <li>TTL 设计原则：<b>略长于业务生命周期</b>。例如支付超时 15 分钟，
 *       幂等 Key 设 30 分钟（覆盖用户的整个重试窗口）。</li>
 * </ul>
 *
 * <p><b>三、Key 与数据结构的对应关系（设计决策）</b></p>
 * <table border="1">
 *   <tr><th>业务场景</th><th>数据结构</th><th>为什么选它</th></tr>
 *   <tr><td>票种库存预扣</td><td>String（数字）</td>
 *       <td>只需 DECRBY 原子递减，String 最省内存，且能配合 Lua 脚本</td></tr>
 *   <tr><td>用户限购计数</td><td>Hash 或 Set</td>
 *       <td>Hash 可记录「已购数量 + 明细」，Set 只能判断「是否买过」。
 *           本项目用 Hash：field=票种ID, value=已购数量</td></tr>
 *   <tr><td>候补队列</td><td>ZSet</td>
 *       <td>需要「按加入时间排序 + 取队首」，ZSet 的 score 天然支持，
 *           ZPOPMIN 是 O(logN)，比「查 DB ORDER BY LIMIT 1」快几个数量级</td></tr>
 *   <tr><td>幂等标记</td><td>String + SETNX</td>
 *       <td>SETNX 是原子操作，天然适合「只有第一次成功」的语义</td></tr>
 *   <tr><td>分布式锁</td><td>String（Redisson RLock）</td>
 *       <td>Redisson 封装了锁续期（看门狗）、可重入、Lua 原子释放</td></tr>
 *   <tr><td>限流计数</td><td>String + INCR + EXPIRE</td>
 *       <td>固定窗口限流的最小实现；滑动窗口可用 ZSet</td></tr>
 * </table>
 *
 * <p><b>四、⚠️ 「预留未启用」标记的含义（清理代码前必读）</b></p>
 * <ul>
 *   <li>带此标记的常量是<b>已规划但尚未接线</b>的 Key，保留是为了记录设计意图，
 *       <b>不代表当前代码在用</b>。</li>
 *   <li>判断一个常量是否该删，标准不是「有没有被引用」，而是
 *       <b>「它的设计意图是否已被别的机制取代」</b>。被取代的才删
 *       （例：{@code stock:flow} 已由 DB 表 {@code t_stock_flow} 取代，故移除）。</li>
 *   <li>反面教材：{@code session:detail} 曾经「有删除逻辑、没有写入逻辑」，
 *       制造了「缓存已生效」的假象 —— 这种自相矛盾的半成品必须清掉，
 *       而不是加个标记留着。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public final class RedisKeyConstants {

    private RedisKeyConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    // ==================================================================================
    //  一、库存相关
    // ==================================================================================

    /**
     * 票种可售库存。Key 模板：{@code stock:{sessionId}:{ticketTypeId}}
     * <p><b>值类型</b>：String（数字），单位为「张」。</p>
     * <p><b>写入时机</b>：放票前预热（定时任务扫描待放票场次）。</p>
     * <p><b>消费方式</b>：Lua 脚本中 {@code DECRBY}，保证「检查 + 扣减」原子。</p>
     */
    public static final String STOCK_TICKET = "stock:%d:%d";

    /**
     * 票种库存 Key 的<b>扫描模式</b>（供 {@code SCAN} 使用）。
     *
     * <p>⚠️ 该模式会<b>同时匹配到 {@code stock:ready:{sessionId}}</b> 这类同前缀的 Key，
     * 解析时必须校验第二段是否为纯数字，否则会把「预热标记」误当成库存 Key 处理。</p>
     */
    public static final String STOCK_TICKET_PATTERN = "stock:*";

    /**
     * 库存预热完成标记。Key 模板：{@code stock:ready:{sessionId}}
     * <p><b>为什么需要</b>：放票瞬间若库存还没预热完，用户请求会打到 DB。
     * 该标记用于「库存未就绪则快速失败」，避免带病放票。</p>
     *
     * <p>⚠️ <b>预留未启用</b>：当前放票任务未写入该标记，抢票链路也未校验。</p>
     */
    public static final String STOCK_READY = "stock:ready:%d";

    // ==================================================================================
    //  二、限购相关
    // ==================================================================================

    /**
     * 用户在某场次的已购数量。Key 模板：{@code quota:{sessionId}:{userId}}
     * <p><b>值类型</b>：Hash，field = ticketTypeId，value = 已购数量。</p>
     * <p><b>⚠️ 为什么不用 Set</b>：Set 只能表达「买过 / 没买过」，
     * 无法表达「限购 2 张，已买 1 张」这种计数语义。</p>
     * <p><b>⚠️ Redis 只是第一道防线</b>：DB 侧还有 {@code t_user_session_quota}
     * 唯一索引 + 条件更新做最终保证。Redis 丢数据时不会导致限购失效。</p>
     */
    public static final String QUOTA_USER_SESSION = "quota:%d:%d";

    // ==================================================================================
    //  三、幂等相关
    // ==================================================================================

    /**
     * 请求幂等标记。Key 模板：{@code idem:{userId}:{requestId}}
     * <p><b>值类型</b>：String，值为首次执行的订单号（重放时直接返回该订单号）。</p>
     * <p><b>写入方式</b>：{@code SET key value NX EX 1800} —— 一条命令同时完成
     * 「不存在才写入」+「设置过期」，避免 SETNX + EXPIRE 两条命令间的宕机窗口。</p>
     */
    public static final String IDEMPOTENT_REQUEST = "idem:%d:%s";

    // ==================================================================================
    //  四、分布式锁
    // ==================================================================================

    /**
     * 候补递补锁。Key 模板：{@code lock:waitlist:{sessionId}:{ticketTypeId}}
     * <p><b>为什么需要</b>：库存回补可能由「用户取消」「超时关闭」「退款」三处触发，
     * 若并发回补，同一库存可能被重复递补给多个候补用户 → 超卖。
     * 加锁保证同一票种的递补动作串行执行。</p>
     */
    public static final String LOCK_WAITLIST_PROMOTE = "lock:waitlist:%d:%d";

    /**
     * 订单状态变更锁（兜底）。Key 模板：{@code lock:order:{orderNo}}
     * <p>⚠️ 正常情况下状态变更靠 DB 的 CAS 就够了，不需要分布式锁。
     * 该锁仅用于「需要跨 Redis + DB 的复合操作」（如取消 + 回补库存 + 触发递补）。</p>
     *
     * <p>⚠️ <b>预留未启用</b>：当前实现未使用（CAS 已足够）。</p>
     */
    public static final String LOCK_ORDER = "lock:order:%s";

    /**
     * 文档向量化锁。Key 模板：{@code lock:ai:doc:{docId}}
     * <p><b>为什么需要</b>：运营可能重复点击「重新向量化」，
     * 加锁避免同一文档被并行处理导致 chunk 数据重复。</p>
     *
     * <p>⚠️ <b>预留未启用</b>：当前向量化流程未加锁。</p>
     */
    public static final String LOCK_AI_DOCUMENT = "lock:ai:doc:%d";

    // ==================================================================================
    //  五、候补队列
    // ==================================================================================

    /**
     * 候补队列（ZSet）。Key 模板：{@code waitlist:{sessionId}:{ticketTypeId}}
     * <p><b>score</b>：加入候补的毫秒时间戳（保证先后顺序）。</p>
     * <p><b>member</b>：userId。</p>
     * <p><b>取队首</b>：{@code ZPOPMIN}，O(logN) 且原子。</p>
     */
    public static final String WAITLIST_QUEUE = "waitlist:%d:%d";

    // ==================================================================================
    //  六、场次缓存
    // ==================================================================================

    /**
     * 场次详情缓存。Key 模板：{@code session:detail:{sessionId}}
     * <p><b>值类型</b>：String（JSON）。</p>
     * <p><b>⚠️ 必须包含 saleStartTime</b>：放票时间校验必须用缓存里的服务端时间，
     * 而不是前端传来的时间（前端时间可篡改）。</p>
     *
     * <p>⚠️ <b>预留未启用，且默认不要启用</b>：{@code SessionService.getSessionDetail()}
     * 刻意直接查 DB —— 返回体含「实时余票」，把整个 VO 缓存起来会让用户看到过期余票。
     * 若将来确实要缓存，<b>只能缓存场次的静态字段</b>（标题 / 时间 / 场馆），
     * 余票必须每次实时读 {@code stock:} 键。</p>
     */
    public static final String SESSION_DETAIL = "session:detail:%d";

    /**
     * 场次列表缓存。Key 模板：{@code session:list:{category}:{page}}
     *
     * <p>⚠️ <b>预留未启用</b>：当前列表直接查 DB。启用前需先解决
     * 「运营改场次后如何失效分页缓存」—— 分页 Key 维度多，逐页删除代价高。</p>
     */
    public static final String SESSION_LIST = "session:list:%d:%d";

    /**
     * 放票中场次集合（Set）。用于定时任务快速找到需要预热的场次。
     *
     * <p>⚠️ <b>预留未启用</b>：当前放票任务直接扫 DB 的 {@code t_session}。</p>
     */
    public static final String SESSION_ON_SALE_SET = "session:on-sale";

    // ==================================================================================
    //  七、限流
    // ==================================================================================

    /**
     * 限流计数（单秒窗口）。Key 模板：{@code rate:{维度}:{标识}:{yyyyMMddHHmmss}}
     *
     * <p>维度取自 {@code RateLimit.Dimension} 枚举的小写名（{@code user} / {@code ip} / {@code global}），
     * 由 {@code RateLimitAspect.buildRateKey()} 拼接。三个维度<b>共用同一个模板</b> ——
     * 此前按维度拆成 {@code rate:user:%d:%s} 等三个常量，与通用模板同形冗余，已合并。</p>
     *
     * <p><b>三个维度的设计意图</b>：{@code user} 最公平（一人刷不影响他人）；
     * {@code ip} 拦住「同一台机器注册大量账号绕过用户级限流」；
     * {@code global} 是最后一道闸门。降级顺序 USER → IP → GLOBAL，<b>绝不跳过限流</b>。</p>
     *
     * <p><b>实现</b>：{@code INCR} + 首次设置 {@code EXPIRE 1}，
     * 构成「每秒固定窗口」限流。返回值为当前秒内请求数，超过阈值则拒绝。</p>
     *
     * <p><b>为什么 Key 里带时间戳</b>：固定窗口限流的标准做法 ——
     * 每秒一个独立计数器，天然实现「窗口滚动」，无需额外清理。</p>
     */
    public static final String RATE_LIMIT = "rate:%s:%s:%s";

    /**
     * 限流计数（多秒窗口，分桶）。Key 模板：{@code rate:{维度}:{标识}:{业务key}:{桶号}}
     *
     * <p>桶号 = {@code 当前秒 / 窗口大小}，保证同一窗口内的请求落在同一个 Key 上，
     * 避免「窗口边界处瞬时放行双倍流量」。</p>
     */
    public static final String RATE_LIMIT_BUCKET = "rate:%s:%s:%s:%d";

    // ==================================================================================
    //  八、AI 知识库
    // ==================================================================================

    /**
     * 文档当前生效版本号。Key 模板：{@code ai:doc:version:{docId}}
     * <p><b>为什么需要版本号</b>：文档更新时要重建全部 chunk。
     * 若直接覆盖，用户在重建过程中会检索到「半新半旧」的知识。
     * 用版本号实现「先写完新版本，再原子切换生效版本」，同时支持一键回滚。</p>
     *
     * <p>⚠️ <b>预留未启用</b>：当前文档更新直接覆盖 chunk，未做版本切换。</p>
     */
    public static final String AI_DOC_VERSION = "ai:doc:version:%d";

    /**
     * AI 问答结果缓存（相同问题短时间内直接返回，省 token）。
     * Key 模板：{@code ai:qa:cache:{md5(question)}}
     */
    public static final String AI_QA_CACHE = "ai:qa:cache:%s";

    /**
     * AI 会话上下文。Key 模板：{@code ai:chat:ctx:{chatSessionId}}
     * <p><b>值类型</b>：List，存放最近 N 轮问答（用于多轮对话的 Query Rewrite）。</p>
     *
     * <p>⚠️ <b>预留未启用</b>：当前问答不保留多轮上下文。</p>
     */
    public static final String AI_CHAT_CONTEXT = "ai:chat:ctx:%d";

    // ==================================================================================
    //  九、统计
    // ==================================================================================

    /**
     * 场次实时预约量计数（看板用）。Key 模板：{@code stat:order:{sessionId}}
     * <p><b>为什么不用 SELECT COUNT(*)</b>：看板要秒级刷新，
     * 大表 COUNT 会拖垮数据库。Redis INCR 是 O(1)，看板直接读。</p>
     *
     * <p>⚠️ <b>预留未启用</b>：当前看板走 {@code t_daily_stat} 预聚合表，未用 Redis 计数。</p>
     */
    public static final String STAT_SESSION_ORDER_COUNT = "stat:order:%d";

    /**
     * 全局实时抢票 QPS 计数。
     *
     * <p>⚠️ <b>预留未启用</b>：当前未做实时 QPS 统计。</p>
     */
    public static final String STAT_GLOBAL_QPS = "stat:global:qps:%s";

    // ==================================================================================
    //  九、鉴权
    // ==================================================================================

    /**
     * 手机验证码。Key 模板：{@code auth:code:{mobile}}
     * <p><b>值类型</b>：String（6 位数字）。</p>
     * <p><b>为什么放 Redis 而不是 DB</b>：
     * ① 验证码是<b>短生命周期</b>数据（5 分钟），DB 存储需额外的清理任务；
     * ② Redis 的 TTL 天然实现「自动过期」，无需定时删除；
     * ③ 校验是高频操作，走内存比走磁盘快几个数量级。</p>
     * <p>⚠️ 生产环境应把验证码<b>哈希后存储</b>（如存 MD5），
     * 防止 Redis 被拖库后验证码泄露（虽然有效期只有 5 分钟）。</p>
     */
    public static final String AUTH_VERIFY_CODE = "auth:code:%s";

    /**
     * 验证码发送频率限制。Key 模板：{@code auth:code:limit:{mobile}}
     * <p><b>为什么必须限制发送频率</b>：短信是要花钱的。
     * 不限制的话，攻击者可以用脚本刷爆你的短信账户余额（真实的资金损失）。</p>
     * <p>本项目采用「60 秒内只能发一次」的简单策略；
     * 生产环境应叠加「单手机号每日上限」「单 IP 每小时上限」。</p>
     */
    public static final String AUTH_CODE_SEND_LIMIT = "auth:code:limit:%s";

    /**
     * Token 黑名单。Key 模板：{@code auth:blacklist:{jti}}
     * <p><b>解决什么问题</b>：JWT 是无状态的，签发后无法撤回。
     * 用户改密码、账号被封禁时，旧 token 在过期前仍然有效 —— 这是安全隐患。</p>
     * <p><b>实现方式</b>：把需要作废的 token 的 {@code jti} 写入 Redis，
     * TTL 设为该 token 的<b>剩余有效期</b>（token 自然过期后黑名单记录也无意义了）。</p>
     * <p>⚠️ <b>代价</b>：每次鉴权都要查一次 Redis，等于部分放弃了「无状态」的优势。
     * 所以只把「需要作废」的 token 放进来，而不是所有 token。</p>
     */
    public static final String AUTH_TOKEN_BLACKLIST = "auth:blacklist:%s";

    /**
     * 运营账号登录失败次数。Key 模板：{@code auth:login:fail:{username}}
     * <p><b>为什么需要</b>：防止密码被暴力破解。
     * 连续失败 N 次后锁定账号一段时间，让暴力破解的成本变得不可接受。</p>
     * <p>⚠️ 运营账号权限高（可下架场次、强制取消订单），
     * 比 C 端用户更需要这层保护。</p>
     */
    public static final String AUTH_LOGIN_FAIL_COUNT = "auth:login:fail:%s";

    // ==================================================================================
    //  TTL 统一管理（秒）
    // ==================================================================================

    /**
     * TTL 常量集合。
     * <p><b>统一管理的好处</b>：调整过期策略时只改一处，
     * 避免「同一个 Key 在两处被设置了不同的过期时间」这种隐蔽 bug。</p>
     */
    public static final class Ttl {

        private Ttl() {
            throw new UnsupportedOperationException("常量类禁止实例化");
        }

        /**
         * 幂等标记：30 分钟。
         * <p>理由：支付超时是 15 分钟，用户重试窗口通常不超过 2 倍超时时间。</p>
         */
        public static final long IDEMPOTENT = 30 * 60L;

        /**
         * <b>场次级 Key 的兜底 TTL：7 天。</b>
         *
         * <p>⚠️ <b>这不是「限购 TTL」，只是兜底值。</b>场次级 Key（库存 {@code stock:}、
         * 限购 {@code quota:}）的真实寿命应由<b>场次停售时间</b>决定 ——
         * 即 {@code SessionInfo.saleTtlSeconds()}。本常量只用于两种情况：
         * ① 调用方拿不到 {@code SessionInfo}；② Key 原本就没有 TTL（异常数据）。</p>
         *
         * <p>⚠️ <b>历史教训（2026-10-07 修复）</b>：本常量原名 {@code QUOTA = 48 小时}，
         * 被限购逻辑当成<b>真实 TTL</b> 使用。而本项目的售卖窗口<b>没有长度上限</b>
         * （{@code SessionServiceImpl.validateTimeRange()} 只校验时间先后顺序），
         * 实测存在 441 小时（18 天）的合法窗口 → 限购键在售卖中途过期，
         * 用户可再买一轮，限购形同虚设。</p>
         *
         * <p><b>教训</b>：把「与具体场次相关的值」放进全局常量类，
         * 会让「它本来就不该是常量」这件事变得不可见 ——
         * 它看起来和 {@code SESSION_DETAIL = 600L} 一样合理，没人会质疑。
         * 当时那句注释「场次通常提前数天放票」与「48 小时」的值本身就已自相矛盾。</p>
         */
        public static final long SESSION_SCOPE_FALLBACK = 7 * 24 * 3600L;

        /**
         * 分布式锁：30 秒（业务操作通常远快于此）。
         * <p>⚠️ 注意：用 Redisson 时无需手动设置，看门狗会自动续期。</p>
         */
        public static final long LOCK = 30L;

        /**
         * 场次详情缓存：10 分钟。
         * <p>⚠️ 不能设太长：库存与状态会变，过长会导致用户看到「已售罄但实际有票」。</p>
         *
         * <p>⚠️ <b>预留未启用</b>：{@code SessionService.getSessionDetail()} 刻意不缓存
         * （返回体含实时余票）。详见 {@code RedisKeyConstants.SESSION_DETAIL} 的说明。</p>
         */
        public static final long SESSION_DETAIL = 600L;

        /**
         * 限流窗口：1 秒（固定窗口）。
         */
        public static final long RATE_LIMIT_WINDOW = 1L;

        /**
         * AI 问答缓存：1 小时。
         */
        public static final long AI_QA_CACHE = 3600L;

        /**
         * AI 会话上下文：2 小时。
         */
        public static final long AI_CHAT_CONTEXT = 7200L;

        /**
         * 手机验证码有效期：5 分钟。
         * <p>⚠️ 不宜过长：验证码是「临时凭证」，有效期越长被撞库/爆破的窗口越大。
         * 5 分钟足够用户完成输入（含短信到达延迟）。</p>
         */
        public static final long AUTH_VERIFY_CODE = 5 * 60L;

        /**
         * 验证码发送间隔：60 秒。
         * <p><b>这是「钱」的约束</b>：短信按条计费，
         * 不限制频率会被脚本刷爆短信账户余额。</p>
         */
        public static final long AUTH_CODE_SEND_INTERVAL = 60L;

        /**
         * 登录失败锁定窗口：15 分钟。
         * <p>连续失败 5 次后锁定 15 分钟，让暴力破解的尝试频率降到不可接受。</p>
         */
        public static final long AUTH_LOGIN_FAIL_WINDOW = 15 * 60L;

        /**
         * 运营账号最大连续登录失败次数。
         */
        public static final int AUTH_MAX_LOGIN_FAIL = 5;
    }
}
