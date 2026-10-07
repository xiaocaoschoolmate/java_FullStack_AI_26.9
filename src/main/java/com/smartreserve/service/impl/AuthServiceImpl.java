package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.JwtUtil;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.config.properties.JwtProperties;
import com.smartreserve.dto.auth.LoginDTO;
import com.smartreserve.dto.auth.OpsLoginDTO;
import com.smartreserve.entity.OpsUser;
import com.smartreserve.entity.User;
import com.smartreserve.mapper.OpsUserMapper;
import com.smartreserve.mapper.UserMapper;
import com.smartreserve.service.AuthService;
import com.smartreserve.vo.auth.LoginVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;

/**
 * 鉴权服务实现   手机验证码发送、C 端登录（含自动注册）、运营端登录、登出
 *
 * <p><b>一、验证码生成：为什么用 {@code SecureRandom} 而不是 {@code Random}</b></p>
 * <table border="1">
 *   <tr><th>类</th><th>随机源</th><th>可预测性</th><th>适用场景</th></tr>
 *   <tr><td>{@code java.util.Random}</td>
 *       <td>线性同余伪随机（48 位种子）</td>
 *       <td>❌ <b>已知连续两个输出即可推算出后续所有输出</b></td>
 *       <td>模拟数据、游戏随机、抽样</td></tr>
 *   <tr><td>{@code java.security.SecureRandom}</td>
 *       <td>操作系统熵池（{@code /dev/urandom}）</td>
 *       <td>✅ 密码学安全，不可预测</td>
 *       <td>验证码、Token、密钥、盐值</td></tr>
 * </table>
 * <p>用 {@code Random} 生成验证码，攻击者只要拿到几个历史验证码，
 * 就能推算出「下一个验证码是什么」—— 验证码形同虚设。</p>
 *
 * <p><b>二、⚠️ 自动注册的并发问题（本类最容易被忽略的坑）</b></p>
 * <pre>
 *   两个请求同时用同一个新手机号登录：
 *     请求A: SELECT * FROM t_user WHERE mobile = '138...'  → 无结果
 *     请求B: SELECT * FROM t_user WHERE mobile = '138...'  → 无结果
 *     请求A: INSERT INTO t_user (...)  → 成功
 *     请求B: INSERT INTO t_user (...)  → ❌ DuplicateKeyException
 *
 *   ✅ 正确处理：捕获 DuplicateKeyException 后【重新查询】
 *      —— 说明另一个线程刚注册成功，直接用它创建的用户即可。
 *      这比「加分布式锁」更轻量，因为唯一索引本身就是最可靠的并发控制。
 * </pre>
 *
 * <p><b>三、⚠️ 登出的正确实现（JWT 的固有缺陷）</b></p>
 * <ul>
 *   <li>JWT 是无状态的，服务端「忘不掉」已签发的 token —— 这是无状态的代价。</li>
 *   <li>所以登出 = 把该 token 的 {@code jti} 写入 Redis 黑名单，
 *       TTL 设为 token 的<b>剩余有效期</b>（token 自然过期后，黑名单记录也没必要存在了）。</li>
 *   <li>⚠️ 这不是「真正的失效」——token 本身依然有效，
 *       只是拦截器会先查黑名单。所以<b>拦截器必须实现黑名单检查</b>，否则登出形同虚设。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @Transactional} 与「非数据库操作」的关系</b>：
 *       Redis 写入<b>不参与</b>数据库事务。若在事务中写 Redis 后事务回滚，
 *       Redis 的数据不会回滚 —— 这就是为什么「发验证码」方法<b>不加</b> {@code @Transactional}：
 *       它只操作 Redis，加事务只会让人误以为「Redis 也会回滚」。</li>
 *   <li><b>BCrypt 的 {@code matches} 而非 {@code encode().equals()}</b>：
 *       每次 encode 都生成新盐，结果必然不同。
 *       详见 {@code PasswordConfig} 的说明。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final UserMapper userMapper;
    private final OpsUserMapper opsUserMapper;
    private final RedisUtil redisUtil;
    private final JwtUtil jwtUtil;
    private final JwtProperties jwtProperties;
    private final PasswordEncoder passwordEncoder;

    /**
     * 验证码位数
     */
    private static final int CODE_LENGTH = 6;

    /**
     * 是否开启「模拟短信」（学习项目用，验证码直接打印到日志）。
     * <p>⚠️ 生产环境必须为 false（application-prod.yml 中已配置）。</p>
     */
    @Value("${biz.auth.mock-sms-enabled:true}")
    private boolean mockSmsEnabled;

    /**
     * 密码学安全的随机数生成器。
     * <p>⚠️ 必须是 {@code static final} 单例：{@code SecureRandom} 的初始化
     * 需要读取系统熵池，每次 new 都有开销，且频繁 new 在熵不足时会阻塞。</p>
     */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    // ==================================================================================
    //  一、发送验证码
    // ==================================================================================

    /**
     * 发送手机验证码。
     *
     * <p>⚠️ <b>本方法不加 {@code @Transactional}</b>：它只操作 Redis，
     * 而 Redis 不参与数据库事务。加了事务只会造成「Redis 会回滚」的误解。</p>
     *
     * @param mobile   手机号
     * @param clientIp 客户端 IP
     */
    @Override
    public void sendVerifyCode(String mobile, String clientIp) {
        // ---------- ① 发送频率限制（保护短信账户余额） ----------
        String limitKey = String.format(RedisKeyConstants.AUTH_CODE_SEND_LIMIT, mobile);
        // 【这行代码在干嘛】发送频控：用 Redis 的 SET NX（不存在才写入）做「60 秒内同一手机号只能发一次」。
        //   ① 为什么用 SETNX 而不是先 GET 再 SET：两步之间会插入并发请求，两个请求都能通过检查 → 短信被重复发送。
        //      而 SETNX 是 Redis 单命令原子操作，「判断 + 占位」一步完成。
        //   ② 为什么必须限：不限的话，一台脚本就能把短信费用刷爆，还会骚扰用户（短信轰炸）。
        Boolean allowed = redisUtil.setIfAbsent(limitKey, "1",
                RedisKeyConstants.Ttl.AUTH_CODE_SEND_INTERVAL);
        if (Boolean.FALSE.equals(allowed)) {
            throw new BizException(ResultCode.VERIFY_CODE_SEND_TOO_FREQUENT,
                    "验证码发送过于频繁，请 " + RedisKeyConstants.Ttl.AUTH_CODE_SEND_INTERVAL + " 秒后再试");
        }

        // ---------- ② 生成验证码（密码学安全随机） ----------
        // 【这行代码在干嘛】生成一个定长的数字验证码。
        //   为什么不用 Math.random()/Random：它们的伪随机序列在知道种子后可被预测，属于安全漏洞；
        //   验证码是安全凭证，必须用 SecureRandom（操作系统熵源）。
        String code = generateNumericCode(CODE_LENGTH);

        // ---------- ③ 写入 Redis（TTL 5 分钟） ----------
        String codeKey = String.format(RedisKeyConstants.AUTH_VERIFY_CODE, mobile);
        // 【这行代码在干嘛】把验证码写进 Redis，并设置 5 分钟过期时间（TTL）。
        //   ① 为什么放 Redis 而不是存数据库：验证码是「高频写、5 分钟就作废」的临时数据，
        //      用 Redis 的 TTL 自动过期，避免为它建表 + 写定时清理任务。
        //   ② 为什么必须有 TTL：没有过期时间的验证码等于永久有效，安全上不可接受。
        redisUtil.set(codeKey, code, RedisKeyConstants.Ttl.AUTH_VERIFY_CODE);

        // ---------- ④ 发送短信 ----------
        // TODO(W1+): 接入真实短信服务（阿里云/腾讯云 SMS）
        //   接入时注意：① 发送失败要删除 Redis 中的验证码并释放频率限制
        //              ② 短信内容不能包含敏感信息
        //              ③ 需要处理运营商侧的发送回执
        if (mockSmsEnabled) {
            // 直接打印到日志，方便本地联调  生产环境必须关闭
            log.warn("[模拟短信] 手机号={}, 验证码={}, IP={} （⚠️ 仅开发环境，生产必须关闭 mock-sms-enabled）",
                    mobile, code, clientIp);
        } else {
            log.info("[验证码已发送] 手机号={}, IP={}", mobile, clientIp);
        }
    }

    // ==================================================================================
    //  二、C 端登录（手机号 + 验证码）
    // ==================================================================================

    /**
     * C 端用户登录（不存在则自动注册）。
     *
     * @param dto 登录参数
     * @return 登录结果
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】手机号 + 验证码登录，是 C 端的唯一登录入口。
    //   完整顺序：校验验证码 → 查用户 → 不存在就自动注册 → 校验账号状态 → 签发 JWT → 组装返回。
    //   ① 为什么把「校验验证码」放第一步：它是唯一的前置门槛，没过就不用查库、不用注册，尽早失败。
    public LoginVO loginByMobile(LoginDTO dto) {
        String mobile = dto.getMobile();

        // ---------- ① 校验验证码 ----------
        // 【这行代码在干嘛】调用私有方法校验验证码。
        //   注意它是「值比对 + 立刻删除」两步（见下面 verifyCode 的实现），
        //   所以同一个验证码只能用一次 —— 这是防重放攻击的关键。
        verifyCode(mobile, dto.getVerifyCode());

        // ---------- ② 查询用户，不存在则自动注册 ----------
        User user = userMapper.selectOne(
                Wrappers.<User>lambdaQuery().eq(User::getMobile, mobile));

        boolean firstLogin = false;
        if (user == null) {
            // 【这行代码在干嘛】用户不存在时自动注册 —— 这就实现了「首次登录即注册」，不需要单独的注册接口。
            //   ① 为什么能省掉注册接口：手机号已被验证码验证过（证明用户拥有该号码），直接建号是安全的；
            //      少一个接口就少一份校验逻辑和一次前端跳转。
            //   ② 并发注册怎么办：靠 t_user 的 uk_mobile 唯一索引兜底，插入冲突时捕获 DuplicateKeyException 后重查，
            //      用数据库唯一约束做并发控制，比加分布式锁更轻。
            user = registerNewUser(mobile, dto.getRegisterSource());
            firstLogin = true;
            log.info("[自动注册] 新用户注册成功: userId={}, mobile={}", user.getId(), mobile);
        }

        // ---------- ③ 校验账号状态（必须在签发 token 之前） ----------
        assertUserUsable(user);

        // ---------- ④ 更新最后登录时间 ----------
        // ⚠️ 只更新一个字段，用 UpdateWrapper 而非 updateById 全字段更新，
        //    避免把并发场景下的旧值覆盖回去（丢失更新）
        User update = new User();
        update.setId(user.getId());
        update.setLastLoginTime(LocalDateTime.now());
        userMapper.updateById(update);

        // ---------- ⑤ 签发 token ----------
        // 【这行代码在干嘛】给这个用户签发 JWT（C 端 token）。
        //   ① 载荷里放了 userId / userType=1(C端) / jti，其中 jti 是给「登出黑名单」用的唯一标识；
        //   ② 为什么签发时就要校验密钥长度：HS256 要求密钥 ≥32 字节，配错了要在启动/签发时就暴露，
        //      而不是等上线后被安全扫描发现。
        String token = jwtUtil.createClientToken(user.getId());

        log.info("[C端登录成功] userId={}, mobile={}, firstLogin={}", user.getId(), mobile, firstLogin);
        return buildLoginVO(token, user, firstLogin);
    }

    // ==================================================================================
    //  三、运营端登录（用户名 + 密码）
    // ==================================================================================

    /**
     * 运营账号登录。
     *
     * @param dto 登录参数
     * @return 登录结果
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LoginVO opsLogin(OpsLoginDTO dto) {
        String username = dto.getUsername();

        // ---------- ① 检查是否已被锁定（防暴力破解） ----------
        String failKey = String.format(RedisKeyConstants.AUTH_LOGIN_FAIL_COUNT, username);
        Object failCountObj = redisUtil.get(failKey);
        if (failCountObj != null
                && Integer.parseInt(failCountObj.toString()) >= RedisKeyConstants.Ttl.AUTH_MAX_LOGIN_FAIL) {
            log.warn("[运营登录] 账号已锁定: username={}, failCount={}", username, failCountObj);
            throw new BizException(ResultCode.LOGIN_FAIL_LOCKED);
        }

        // ---------- ② 查询账号 ----------
        OpsUser opsUser = opsUserMapper.selectOne(
                Wrappers.<OpsUser>lambdaQuery().eq(OpsUser::getUsername, username));

        // ---------- ③ 校验密码 ----------
        // ⚠️ 关键安全细节：账号不存在与密码错误必须返回【同一个错误码】
        //    若分开提示，攻击者可以先用「账号不存在」枚举出有效用户名，
        //    再针对性地爆破密码。这是信息泄露的典型场景。
        if (opsUser == null || !passwordEncoder.matches(dto.getPassword(), opsUser.getPasswordHash())) {
            recordLoginFail(failKey, username);
            log.warn("[运营登录失败] username={}", username);
            throw new BizException(ResultCode.OPS_PASSWORD_ERROR);
        }

        // ---------- ④ 校验账号状态 ----------
        if (opsUser.getStatus() == null || opsUser.getStatus() != 1) {
            throw new BizException(ResultCode.OPS_USER_DISABLED);
        }

        // ---------- ⑤ 登录成功：清除失败计数 ----------
        redisUtil.delete(failKey);

        // ---------- ⑥ 更新最后登录时间 ----------
        OpsUser update = new OpsUser();
        update.setId(opsUser.getId());
        update.setLastLoginTime(LocalDateTime.now());
        opsUserMapper.updateById(update);

        // ---------- ⑦ 签发 token ----------
        String token = jwtUtil.createOpsToken(opsUser.getId(), opsUser.getRole());

        log.info("[运营登录成功] opsUserId={}, username={}, role={}",
                opsUser.getId(), username, opsUser.getRole());
        return buildOpsLoginVO(token, opsUser);
    }

    // ==================================================================================
    //  四、登出
    // ==================================================================================

    /**
     * 登出（把 token 加入黑名单）。
     *
     * @param token 当前请求携带的 token
     */
    @Override
    // 【这个方法在干嘛】登出：把当前 token 的 jti 加入 Redis 黑名单，使其「立即失效」。
    //   ① 为什么需要它：JWT 是无状态的，服务端不存会话，用户点登出只是前端删了本地 token，
    //      那个 token 在有效期内【依然合法】—— 被人捡到还能用。黑名单就是补这个洞。
    //   ② 校验成本：每次请求多查一次 Redis（判断 jti 是否在黑名单），换来「可主动失效」的能力。
    public void logout(String token) {
        String jti = jwtUtil.getJti(token);
        if (jti == null) {
            // token 解析不出 jti，无需加入黑名单。两种情况都落在这里：
            //   ① 格式非法（压根不是 JWT）
            //   ② ⚠️ 签名非法（伪造 token）—— getJti 已验签，这里静默忽略，
            //      使登出对非法输入变成「幂等空操作」，避免被用来往 Redis 写任意 key
            return;
        }

        // 【这行代码在干嘛】算出这个 token 还剩多少秒有效。
        //   ① 为什么要算：下面写黑名单时把 Redis key 的 TTL 设成「剩余有效期」而不是固定值 ——
        //      token 自然过期后，黑名单记录也没必要留着，这样黑名单的存储量是有界的（最多等于有效期内被登出的 token 数）。
        //   ② 快过期的 token 就直接返回，不用写黑名单（拦截器的验期会拦住它）。
        long remainingSeconds = jwtUtil.getRemainingSeconds(token);
        if (remainingSeconds <= 0) {
            // token 已过期，无需加入黑名单（拦截器的过期校验会拦住它）
            return;
        }

        // ⚠️ TTL 设为 token 的剩余有效期：token 自然过期后，黑名单记录也没必要存在
        // ⚠️ 再叠加一道封顶（2026-10-07 加）：合法 token 的剩余有效期【不可能】超过
        //    配置的有效期（biz.jwt.expire-minutes），超出即异常数据。
        //    这是纵深防御 —— 即使上游哪天漏了验签，也挡得住「超长 TTL 撑爆 Redis」。
        long ttlSeconds = Math.min(remainingSeconds, jwtProperties.getExpireMinutes() * 60);
        String blacklistKey = String.format(RedisKeyConstants.AUTH_TOKEN_BLACKLIST, jti);
        redisUtil.set(blacklistKey, "1", ttlSeconds);

        log.info("[登出] token 已加入黑名单: jti={}, TTL={}秒（token 剩余 {}秒）",
                jti, ttlSeconds, remainingSeconds);
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 生成指定位数的数字验证码。
     *
     * <p>⚠️ 使用 {@code SecureRandom} 而非 {@code Random}，理由见类注释。</p>
     *
     * @param length 位数
     * @return 数字验证码字符串
     */
    private String generateNumericCode(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(SECURE_RANDOM.nextInt(10));
        }
        return sb.toString();
    }

    /**
     * 校验验证码，成功后立即删除（防重放）。
     *
     * @param mobile 手机号
     * @param input  用户输入的验证码
     */
    private void verifyCode(String mobile, String input) {
        String codeKey = String.format(RedisKeyConstants.AUTH_VERIFY_CODE, mobile);
        Object cached = redisUtil.get(codeKey);

        if (cached == null) {
            throw new BizException(ResultCode.VERIFY_CODE_ERROR, "验证码已过期，请重新获取");
        }

        // 【这行代码在干嘛】把用户输入的验证码和 Redis 里缓存的值做比对。
        //   ① 为什么用 cached.toString()：从 Redis 取出来是 Object（经 JSON 反序列化可能是 String/Integer），
        //      统一转字符串再比，避免类型不同导致 equals 恒为 false。
        //   ② 比对失败抛的是 VERIFY_CODE_ERROR 业务异常，不泄露「是验证码不存在还是写错了」这种细节。
        if (!cached.toString().equals(input)) {
            throw new BizException(ResultCode.VERIFY_CODE_ERROR);
        }

        // ⚠️ 校验成功后【立即删除】—— 这是防重放攻击的关键
        //    不删除的话，同一个验证码在 5 分钟内可被无限次使用
        // 【这行代码在干嘛】验证码校验通过后【立即删除】，实现「一次一用」。
        //   ① 不删会怎样：同一个验证码在 5 分钟有效期内可以被无限次复用 ——
        //      攻击者只要截获过一次验证码，就能反复登录。
        //   ② 这也是「防重放」的标准做法：一次性凭证用完即焚。
        redisUtil.delete(codeKey);
    }

    /**
     * 自动注册新用户。
     *
     * <p><b>⚠️ 处理并发注册</b>：两个请求同时用同一新手机号登录时，
     * 会有一个 INSERT 失败（{@code uk_mobile} 唯一索引）。
     * 捕获 {@code DuplicateKeyException} 后<b>重新查询</b>即可 ——
     * 唯一索引本身就是最可靠的并发控制，比加分布式锁更轻量。</p>
     *
     * @param mobile         手机号
     * @param registerSource 注册来源
     * @return 用户实体（含生成的 ID）
     */
    private User registerNewUser(String mobile, Integer registerSource) {
        User user = new User();
        user.setMobile(mobile);
        // 昵称默认用脱敏手机号，用户后续可自行修改
        user.setNickname(LoginVO.maskMobile(mobile));
        user.setStatus(1);
        user.setRiskLevel(0);
        user.setRegisterSource(registerSource == null ? 1 : registerSource);

        try {
            userMapper.insert(user);
            return user;
        } catch (DuplicateKeyException e) {
            // 并发注册：另一个线程刚插入成功，重新查询拿它的结果
            log.info("[自动注册] 并发冲突，改为查询已存在的用户: mobile={}", mobile);
            User existing = userMapper.selectOne(
                    Wrappers.<User>lambdaQuery().eq(User::getMobile, mobile));
            if (existing == null) {
                // 极端情况：插入失败但查不到（可能是事务未提交），直接抛出
                throw new BizException(ResultCode.INTERNAL_SERVER_ERROR, "注册失败，请重试");
            }
            return existing;
        }
    }

    /**
     * 校验用户账号是否可用。
     *
     * @param user 用户实体
     */
    private void assertUserUsable(User user) {
        if (user.getStatus() == null) {
            return;
        }
        // 1 正常 / 2 冻结 / 3 已注销
        if (user.getStatus() == 2) {
            throw new BizException(ResultCode.USER_DISABLED);
        }
        if (user.getStatus() == 3) {
            throw new BizException(ResultCode.USER_DISABLED, "该账号已注销");
        }
    }

    /**
     * 记录运营账号登录失败次数。
     *
     * <p>⚠️ 每次失败都要<b>重置 TTL</b>：否则攻击者可以在窗口快结束时发一次失败请求，
     * 让计数一直保留在临界值，从而绕过锁定。</p>
     *
     * @param failKey  失败计数 Key
     * @param username 用户名
     */
    private void recordLoginFail(String failKey, String username) {
        Long count = redisUtil.increment(failKey, 1);
        // 重置过期时间，保证「窗口内连续失败」才锁定
        redisUtil.expire(failKey, RedisKeyConstants.Ttl.AUTH_LOGIN_FAIL_WINDOW);

        if (count != null && count >= RedisKeyConstants.Ttl.AUTH_MAX_LOGIN_FAIL) {
            log.error("[运营登录] 账号已被锁定: username={}, 连续失败={}次", username, count);
        }
    }

    /**
     * 构建 C 端登录响应。
     *
     * @param token      JWT
     * @param user       用户实体
     * @param firstLogin 是否首次登录
     * @return 登录响应 VO
     */
    private LoginVO buildLoginVO(String token, User user, boolean firstLogin) {
        LoginVO vo = new LoginVO();
        vo.setAccessToken(token);
        vo.setExpireIn(jwtProperties.getExpireMinutes() * 60);
        vo.setExpireAt(System.currentTimeMillis() + jwtProperties.getExpireMinutes() * 60 * 1000);
        vo.setUserId(user.getId());
        vo.setNickname(user.getNickname());
        // ⚠️ 手机号必须脱敏后再返回（个人信息保护法的最小必要原则）
        vo.setMobileMasked(LoginVO.maskMobile(user.getMobile()));
        vo.setFirstLogin(firstLogin);
        return vo;
    }

    /**
     * 构建运营端登录响应。
     *
     * @param token   JWT
     * @param opsUser 运营账号实体
     * @return 登录响应 VO
     */
    private LoginVO buildOpsLoginVO(String token, OpsUser opsUser) {
        LoginVO vo = new LoginVO();
        vo.setAccessToken(token);
        vo.setExpireIn(jwtProperties.getExpireMinutes() * 60);
        vo.setExpireAt(System.currentTimeMillis() + jwtProperties.getExpireMinutes() * 60 * 1000);
        vo.setUserId(opsUser.getId());
        vo.setNickname(opsUser.getUsername());
        vo.setRealName(opsUser.getRealName());
        vo.setRole(opsUser.getRole());
        // 运营账号响应中【不返回】任何密码相关信息
        return vo;
    }
}
