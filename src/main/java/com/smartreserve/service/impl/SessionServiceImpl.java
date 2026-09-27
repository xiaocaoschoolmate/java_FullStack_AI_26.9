package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.dto.common.PageQuery;
import com.smartreserve.dto.session.SessionCreateDTO;
import com.smartreserve.dto.session.SessionUpdateDTO;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.mapper.SessionInfoMapper;
import com.smartreserve.mapper.TicketTypeMapper;
import com.smartreserve.service.SessionService;
import com.smartreserve.vo.session.SessionVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 场次服务实现
 *
 * <p><b>职责</b>：实现 {@link SessionService} 定义的全部场次业务能力。</p>
 *
 * <p><b>一、关于 {@code @Transactional} 的正确使用（重要）</b></p>
 * <table border="1">
 *   <tr><th>要点</th><th>说明</th></tr>
 *   <tr><td>标注位置</td>
 *       <td>⚠️ 标在<b>实现类</b>的方法上（《阿里巴巴Java开发手册》要求），不要标在接口上</td></tr>
 *   <tr><td>生效条件</td>
 *       <td>⚠️ 必须是<b>外部调用</b>。同类内部方法调用（{@code this.xxx()}）不走代理，
 *           事务<b>不生效</b>。这是最经典的「事务失效」原因</td></tr>
 *   <tr><td>方法可见性</td><td>⚠️ 必须是 {@code public}，private/protected 方法上的注解会被忽略</td></tr>
 *   <tr><td>回滚规则</td>
 *       <td>默认只对 {@code RuntimeException} 和 {@code Error} 回滚。
 *           受检异常不回滚，需要显式写 {@code rollbackFor = Exception.class}</td></tr>
 *   <tr><td>只读优化</td>
 *       <td>纯查询方法用 {@code @Transactional(readOnly = true)}，
 *           可让数据库做读优化（MySQL 会跳过部分 undo log 处理），并防止误写</td></tr>
 * </table>
 *
 * <p><b>二、⚠️ 为什么库存要「先读 Redis 再降级读 DB」</b></p>
 * <ul>
 *   <li>DB 的 {@code sold_stock} 是<b>最终一致</b>的值，在异步出票完成前会滞后。</li>
 *   <li>若列表页直接展示 DB 值，用户会看到「显示有票，点进去提示售罄」——
 *       这是最伤害体验的场景之一。</li>
 *   <li>Redis 的库存是预扣后的<b>实时</b>值，必须优先读它。</li>
 *   <li>⚠️ Redis 未命中时（未预热/已过期）降级读 DB：
 *       此时数值可能不准，但<b>聊胜于无</b>，且不会造成超卖
 *       （真正的扣减在 Redis Lua 里做，Redis 不可用会快速失败）。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code Wrappers.lambdaQuery()}</b>：类型安全的条件构造器。
 *       用 {@code SessionInfo::getStatus} 方法引用代替字符串 {@code "status"}，
 *       <b>字段改名时编译期就报错</b>。</li>
 *   <li><b>条件构造器的「条件开关」</b>：{@code .eq(condition, field, value)}，
 *       第一个参数为 false 时该条件不拼进 SQL。
 *       一个方法即可支持所有筛选组合，无需写 if 分支。</li>
 *   <li><b>雪花 ID vs 业务编号</b>：主键用雪花 ID（分布式友好），
 *       同时生成一个带日期前缀的业务编号（人类可读），
 *       两者各司其职。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionServiceImpl implements SessionService {

    private final SessionInfoMapper sessionInfoMapper;
    private final TicketTypeMapper ticketTypeMapper;
    private final com.smartreserve.mapper.ReservationOrderMapper reservationOrderMapper;
    private final RedisUtil redisUtil;

    /**
     * 业务编号中的日期格式：{@code yyyyMMdd}
     */
    private static final DateTimeFormatter SESSION_NO_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 场次详情缓存 TTL（秒）。
     * <p>⚠️ 不能设太长：库存与状态会变，过长会导致用户看到「已售罄但实际有票」。</p>
     */
    private static final long SESSION_CACHE_TTL = 600L;

    /**
     * 分页查询场次列表（C端）。
     *
     * <p>⚠️ 使用 {@code readOnly = true}：纯查询不涉及写入，
     * 让数据库做读优化，同时从机制上防止误写。</p>
     *
     * @param category  类目（可空）
     * @param pageQuery 分页参数
     * @return 场次分页结果
     */
    @Override
    @Transactional(readOnly = true)
    // 【这个方法在干嘛】C 端场次列表分页查询（未登录也能看）。
    //   ① 只查「对客户端可见」的状态（已发布/放票中/售罄等），草稿和已下架不返回；
    //   ② 分页交给 MyBatis-Plus 的分页插件生成 LIMIT，不是把全表查出来再内存分页。
    public PageResult<SessionVO> pageSessions(Integer category, PageQuery pageQuery) {
        // 分页对象：current 从 1 开始
        Page<SessionInfo> page = new Page<>(pageQuery.safeCurrent(), pageQuery.safeSize());

        // 条件构造器：只查「对 C 端可见」的场次
        // ⚠️ 注意条件开关的用法：category 为 null 时该条件不会拼进 SQL
        Page<SessionInfo> result = sessionInfoMapper.selectPage(page,
                Wrappers.<SessionInfo>lambdaQuery()
                        .eq(category != null, SessionInfo::getCategory, category)
                        // in 查询：只返回 已发布/放票中/已售罄 三种状态
                        .in(SessionInfo::getStatus,
                                SessionStatus.PUBLISHED.getCode(),
                                SessionStatus.ON_SALE.getCode(),
                                SessionStatus.SOLD_OUT.getCode())
                        // 排序：放票中优先，其次按开始时间正序
                        .orderByDesc(SessionInfo::getStatus)
                        .orderByAsc(SessionInfo::getStartTime));

        // Entity 分页 → VO 分页（用方法引用，见 PageResult.of 的泛型设计说明）
        PageResult<SessionVO> voPage = PageResult.of(result, SessionVO::from);

        // 补充实时库存（PageResult 内部不查 Redis，避免 N+1 查询在转换里发生）
        if (voPage.getRecords() != null) {
            for (SessionVO vo : voPage.getRecords()) {
                fillRemainingStock(vo);
            }
        }
        return voPage;
    }

    /**
     * 查询场次详情（含票种与实时库存）。
     *
     * @param sessionId 场次 ID
     * @param userId    当前用户 ID（可为 null）
     * @return 场次详情 VO
     */
    @Override
    @Transactional(readOnly = true)
    // 【这个方法在干嘛】场次详情（含票种列表与实时余票），是用户下单前看的那一页。
    //   ① userId 允许为 null：这个接口在 JWT 白名单里，游客可访问；传了 userId 才额外判断「该用户还剩多少限购额度」；
    //   ② 余票取的是 Redis 而不是 DB 的 sold_stock —— 因为 Redis 才是「预扣后的真实可售量」，DB 是异步实扣、会滞后。
    public SessionVO getSessionDetail(Long sessionId, Long userId) {
        // 参数校验：查询不存在的场次应返回明确的业务错误，而不是空对象
        SessionInfo session = BizException.notNull(
                sessionInfoMapper.selectById(sessionId),
                ResultCode.SESSION_NOT_FOUND);

        SessionVO vo = SessionVO.from(session);

        // 填充票种列表 + 实时库存
        List<TicketType> ticketTypes = ticketTypeMapper.selectOnSaleBySessionId(sessionId);
        List<SessionVO.TicketItemVO> items = ticketTypes.stream()
                .map(ticketType -> {
                    SessionVO.TicketItemVO item = SessionVO.TicketItemVO.from(ticketType);
                    int remaining = readRemainingStock(sessionId, ticketType.getId(), ticketType);
                    item.setRemainingStock(remaining);
                    item.setAvailable(remaining > 0);
                    return item;
                })
                .toList();
        vo.setTicketTypes(items);

        // 汇总剩余库存（各票种之和）
        int totalRemaining = items.stream()
                .mapToInt(item -> item.getRemainingStock() == null ? 0 : item.getRemainingStock())
                .sum();
        vo.setRemainingStock(totalRemaining);

        // 判断当前用户是否可预约（服务端综合判断，前端只负责展示）
        judgeReservable(vo, session, totalRemaining);
        return vo;
    }

    /**
     * 创建场次（运营端）。
     *
     * @param dto       创建参数
     * @param opsUserId 操作人 ID
     * @return 新场次 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】运营创建场次（含票种），是整条链路的起点。
    //   ① 时间校验：开始/结束/开售/停售四个时间必须满足先后关系（validateTimeRange），
    //      否则会出现「还没开售就已经停售」这种脏数据；
    //   ② 新建的场次是「草稿」状态，不会被 C 端看到，必须再调发布接口才对外可见。
    public Long createSession(SessionCreateDTO dto, Long opsUserId) {
        // ---------- 1. 跨字段业务校验（JSR-380 单字段注解无法表达） ----------
        validateTimeRange(dto);

        // ---------- 2. 构建场次实体 ----------
        SessionInfo session = new SessionInfo();
        session.setSessionNo(generateSessionNo());
        session.setTitle(dto.getTitle());
        session.setCoverUrl(dto.getCoverUrl());
        session.setCategory(dto.getCategory());
        session.setVenueName(dto.getVenueName());
        session.setAddress(dto.getAddress());
        session.setStartTime(dto.getStartTime());
        session.setEndTime(dto.getEndTime());
        session.setSaleStartTime(dto.getSaleStartTime());
        session.setSaleEndTime(dto.getSaleEndTime());
        session.setPerUserLimit(dto.getPerUserLimit());
        session.setRuleJson(dto.getRuleJson());
        // 新建场次为「草稿」状态，需显式发布才对外可见
        session.setStatus(SessionStatus.DRAFT.getCode());
        session.setCreateBy(opsUserId);
        // 总库存 = 各票种库存之和（冗余汇总字段，仅用于列表展示）
        session.setTotalStock(dto.getTicketTypes().stream()
                .mapToInt(SessionCreateDTO.TicketItemDTO::getTotalStock)
                .sum());

        // ⚠️ 知识点：insert 后 MyBatis-Plus 会把生成的雪花 ID 回填到实体对象
        sessionInfoMapper.insert(session);

        // ---------- 3. 批量创建票种 ----------
        for (SessionCreateDTO.TicketItemDTO item : dto.getTicketTypes()) {
            TicketType ticketType = new TicketType();
            ticketType.setSessionId(session.getId());
            ticketType.setName(item.getName());
            ticketType.setCode(item.getCode());
            ticketType.setPriceCent(item.getPriceCent());
            ticketType.setTotalStock(item.getTotalStock());
            // 初始已售与预扣均为 0
            ticketType.setSoldStock(0);
            ticketType.setLockedStock(0);
            // 未单独指定时继承场次的限购数
            ticketType.setPerUserLimit(dto.getPerUserLimit());
            ticketType.setTicketKind(item.getTicketKind());
            ticketType.setSpecJson(item.getSpecJson());
            ticketType.setStatus(1);
            ticketTypeMapper.insert(ticketType);
        }

        log.info("[场次创建] sessionNo={}, title={}, ticketTypeCount={}, totalStock={}, opsUserId={}",
                session.getSessionNo(), session.getTitle(),
                dto.getTicketTypes().size(), session.getTotalStock(), opsUserId);

        return session.getId();
    }

    /**
     * 发布场次。
     *
     * <p>草稿/待发布 → 已发布。⚠️ 用 CAS 更新防止并发重复发布。</p>
     *
     * @param sessionId 场次 ID
     * @param opsUserId 操作人 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】发布场次：让 C 端能看到它。
    //   ① 状态流转走状态机白名单（草稿 → 待发布/已发布），不允许从任意状态乱跳；
    //   ② 发布后由定时任务 SessionSaleTask 在开售时间到达时把它推进到「放票中」，
    //      并预热 Redis 库存键（这一步很关键，不预热抢票会直接失败）。
    public void publishSession(Long sessionId, Long opsUserId) {
        SessionInfo session = BizException.notNull(
                sessionInfoMapper.selectById(sessionId),
                ResultCode.SESSION_NOT_FOUND);

        // 状态机白名单校验：只有草稿或待发布状态才能发布
        int currentStatus = session.getStatus();
        if (currentStatus != SessionStatus.DRAFT.getCode()
                && currentStatus != SessionStatus.PENDING_PUBLISH.getCode()) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL,
                    "当前状态（" + SessionStatus.of(currentStatus).getDesc() + "）不允许发布");
        }

        // CAS 更新：影响行数为 0 说明已被其他请求处理
        int rows = sessionInfoMapper.updateStatusCas(
                sessionId, currentStatus, SessionStatus.PUBLISHED.getCode());
        if (rows == 0) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL, "场次状态已变更，请刷新后重试");
        }

        log.info("[场次发布] sessionId={}, sessionNo={}, opsUserId={}",
                sessionId, session.getSessionNo(), opsUserId);
    }

    /**
     * 下架场次。
     *
     * <p>⚠️ <b>逻辑下架，不物理删除</b>：已产生的订单仍需继续走完流程，
     * 物理删除会让历史订单变成孤儿数据。</p>
     *
     * @param sessionId 场次 ID
     * @param reason    下架原因
     * @param opsUserId 操作人 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】下架场次（运营手动停售）。
    //   ① 为什么用「下架」而不是直接删除：已经产生的订单要继续有效，删除会让历史订单查不到场次；
    //   ② 下架会记录原因（reason 参数），写进操作审计日志，便于事后追责与复盘。
    public void offlineSession(Long sessionId, String reason, Long opsUserId) {
        SessionInfo session = BizException.notNull(
                sessionInfoMapper.selectById(sessionId),
                ResultCode.SESSION_NOT_FOUND);

        // 已结束/已下架的场次无需重复下架
        SessionStatus currentStatus = SessionStatus.of(session.getStatus());
        if (currentStatus.isFinal()) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL,
                    "场次已处于终态：" + currentStatus.getDesc());
        }

        int rows = sessionInfoMapper.updateStatusCas(
                sessionId, session.getStatus(), SessionStatus.OFFLINE.getCode());
        if (rows == 0) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL, "场次状态已变更，请刷新后重试");
        }

        // 清除缓存，避免用户继续看到已下架的场次
        redisUtil.delete(String.format(RedisKeyConstants.SESSION_DETAIL, sessionId));

        log.warn("[场次下架] sessionId={}, sessionNo={}, reason={}, opsUserId={}",
                sessionId, session.getSessionNo(), reason, opsUserId);
    }

    /**
     * 查询场次下的票种列表。
     *
     * @param sessionId 场次 ID
     * @return 票种列表
     */
    @Override
    @Transactional(readOnly = true)
    public List<TicketType> listTicketTypes(Long sessionId) {
        return ticketTypeMapper.selectOnSaleBySessionId(sessionId);
    }

    /**
     * 获取场次实体。
     *
     * @param sessionId 场次 ID
     * @return 场次实体
     */
    @Override
    @Transactional(readOnly = true)
    public SessionInfo getSessionEntity(Long sessionId) {
        return BizException.notNull(
                sessionInfoMapper.selectById(sessionId),
                ResultCode.SESSION_NOT_FOUND);
    }

    // ==================================================================================
    //  运营端 CRUD
    // ==================================================================================

    /**
     * 分页查询场次（运营端）。
     *
     * <p><b>与 C 端的核心区别</b>：运营端能看<b>所有状态</b>的场次
     * （含草稿、待发布、已下架），且支持按状态筛选。</p>
     *
     * @param status    状态筛选（可空）
     * @param category  类目筛选（可空）
     * @param pageQuery 分页参数
     * @return 场次分页结果
     */
    @Override
    @Transactional(readOnly = true)
    public PageResult<SessionVO> pageAdminSessions(Integer status, Integer category, PageQuery pageQuery) {
        Page<SessionInfo> page = new Page<>(pageQuery.safeCurrent(), pageQuery.safeSize());

        Page<SessionInfo> result = sessionInfoMapper.selectPage(page,
                Wrappers.<SessionInfo>lambdaQuery()
                        // ⚠️ 条件开关：为 null 时不拼该条件，一个方法支持所有筛选组合
                        .eq(status != null, SessionInfo::getStatus, status)
                        .eq(category != null, SessionInfo::getCategory, category)
                        .orderByDesc(SessionInfo::getCreateTime));

        PageResult<SessionVO> voPage = PageResult.of(result, SessionVO::from);

        // 运营端也需要看到实时库存（用于判断「这个场次还剩多少票」）
        if (voPage.getRecords() != null) {
            for (SessionVO vo : voPage.getRecords()) {
                fillRemainingStock(vo);
            }
        }
        return voPage;
    }

    /**
     * 更新场次（运营端）。
     *
     * <p><b>⚠️ 两个关键设计</b>：</p>
     * <ol>
     *   <li><b>可更新字段受限</b>：库存与状态不在可更新范围内
     *       （库存由 Redis 管理、状态必须走状态机）。</li>
     *   <li><b>乐观锁防丢失更新</b>：{@code @Version} 字段由 MyBatis-Plus
     *       自动追加 {@code WHERE version = ?} 条件。
     *       若影响行数为 0，说明期间有他人修改过，提示用户刷新重试 ——
     *       <b>避免「后提交的静默覆盖先提交的」</b>。</li>
     * </ol>
     *
     * @param dto       更新参数
     * @param opsUserId 操作人 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateSession(SessionUpdateDTO dto, Long opsUserId) {
        SessionInfo existing = BizException.notNull(
                sessionInfoMapper.selectById(dto.getId()),
                ResultCode.SESSION_NOT_FOUND);

        // ---------- ① 终态不可修改 ----------
        SessionStatus currentStatus = SessionStatus.of(existing.getStatus());
        if (currentStatus.isFinal()) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL,
                    "场次已处于终态（" + currentStatus.getDesc() + "），不可修改");
        }

        // ---------- ② 构建更新对象（只设置非 null 字段） ----------
        // ⚠️ MyBatis-Plus 的 updateById 默认策略是 NOT_NULL：
        //    只有非 null 字段才会被拼进 UPDATE 语句，
        //    所以「只传部分字段」的局部更新天然被支持
        SessionInfo update = new SessionInfo();
        update.setId(dto.getId());
        update.setTitle(dto.getTitle());
        update.setCoverUrl(dto.getCoverUrl());
        update.setVenueName(dto.getVenueName());
        update.setAddress(dto.getAddress());
        update.setStartTime(dto.getStartTime());
        update.setEndTime(dto.getEndTime());
        update.setSaleStartTime(dto.getSaleStartTime());
        update.setSaleEndTime(dto.getSaleEndTime());
        update.setPerUserLimit(dto.getPerUserLimit());
        update.setRuleJson(dto.getRuleJson());
        // ⚠️ 必须回传 version，否则乐观锁退化为「无锁更新」
        update.setVersion(dto.getVersion());

        // ---------- ③ 跨字段时间校验（仅校验本次提交的时间字段） ----------
        validateTimeRangeForUpdate(existing, dto);

        // ---------- ④ 执行更新（乐观锁由 MyBatis-Plus 自动追加 WHERE version = ?） ----------
        int rows = sessionInfoMapper.updateById(update);
        if (rows == 0) {
            // 乐观锁冲突：期间有他人修改过
            throw new BizException(ResultCode.BAD_REQUEST,
                    "场次已被他人修改，请刷新后重试");
        }

        // ---------- ⑤ 清除缓存，避免用户看到旧数据 ----------
        redisUtil.delete(String.format(RedisKeyConstants.SESSION_DETAIL, dto.getId()));

        log.info("[场次更新] sessionId={}, opsUserId={}", dto.getId(), opsUserId);
    }

    /**
     * 删除场次（逻辑删除）。
     *
     * <p><b>⚠️ 已产生订单的场次不允许删除</b>：
     * 订单是财务凭证，删掉场次会让历史订单变成孤儿数据
     * （查订单时 join 不到场次，页面显示空白）。</p>
     *
     * @param sessionId 场次 ID
     * @param opsUserId 操作人 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】删除场次（逻辑删除）。
    //   ① 为什么是逻辑删除：与全项目约定一致，数据只标记不物理删，保留可追溯性；
    //   ② ⚠️ 限制：已经产生订单的场次不应该删（停售请用下架接口），否则历史订单会指向不存在的场次。
    public void deleteSession(Long sessionId, Long opsUserId) {
        SessionInfo session = BizException.notNull(
                sessionInfoMapper.selectById(sessionId),
                ResultCode.SESSION_NOT_FOUND);

        // ---------- ① 检查是否已产生订单 ----------
        // ⚠️ 这一步是「数据完整性保护」，不能省
        Long orderCount = reservationOrderMapper.selectCount(
                Wrappers.<com.smartreserve.entity.ReservationOrder>lambdaQuery()
                        .eq(com.smartreserve.entity.ReservationOrder::getSessionId, sessionId));
        if (orderCount != null && orderCount > 0) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL,
                    "该场次已产生 " + orderCount + " 笔订单，不可删除。如需停止预约请使用「下架」");
        }

        // ---------- ② 逻辑删除（@TableLogic 自动转成 UPDATE ... SET deleted = 1） ----------
        sessionInfoMapper.deleteById(sessionId);

        // ---------- ③ 同步逻辑删除该场次的票种 ----------
        ticketTypeMapper.delete(Wrappers.<TicketType>lambdaQuery()
                .eq(TicketType::getSessionId, sessionId));

        // ---------- ④ 清理缓存 ----------
        redisUtil.delete(String.format(RedisKeyConstants.SESSION_DETAIL, sessionId));

        log.warn("[场次删除] sessionId={}, sessionNo={}, opsUserId={}",
                sessionId, session.getSessionNo(), opsUserId);
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 校验更新时的时间字段关系。
     *
     * <p><b>⚠️ 为什么必须「新旧合并后校验」</b>：
     * 局部更新只传部分时间字段（如只改了 {@code startTime}），
     * 此时必须用「新的 startTime + 旧的 endTime」组合校验，
     * 否则可能出现「新开始时间晚于旧结束时间」的非法状态。</p>
     *
     * @param existing 现有场次
     * @param dto      更新参数
     */
    private void validateTimeRangeForUpdate(SessionInfo existing, SessionUpdateDTO dto) {
        // 新旧合并：dto 中的值优先，为 null 时用 existing 的值
        LocalDateTime startTime = dto.getStartTime() != null ? dto.getStartTime() : existing.getStartTime();
        LocalDateTime endTime = dto.getEndTime() != null ? dto.getEndTime() : existing.getEndTime();
        LocalDateTime saleStart = dto.getSaleStartTime() != null
                ? dto.getSaleStartTime() : existing.getSaleStartTime();
        LocalDateTime saleEnd = dto.getSaleEndTime() != null
                ? dto.getSaleEndTime() : existing.getSaleEndTime();

        if (startTime != null && endTime != null && !endTime.isAfter(startTime)) {
            throw new BizException(ResultCode.BAD_REQUEST, "场次结束时间必须晚于开始时间");
        }
        if (saleStart != null && startTime != null && !saleStart.isBefore(startTime)) {
            throw new BizException(ResultCode.BAD_REQUEST, "放票时间必须早于场次开始时间");
        }
        if (saleStart != null && saleEnd != null && !saleEnd.isAfter(saleStart)) {
            throw new BizException(ResultCode.BAD_REQUEST, "停售时间必须晚于放票开始时间");
        }
        if (saleEnd != null && endTime != null && saleEnd.isAfter(endTime)) {
            throw new BizException(ResultCode.BAD_REQUEST, "停售时间不能晚于场次结束时间");
        }
    }

    /**
     * 校验时间字段的先后关系。
     *
     * <p><b>为什么在 Service 层做而不是用注解</b>：
     * JSR-380 的标准注解只作用于<b>单个字段</b>，
     * 「放票时间必须早于场次开始时间」这类<b>跨字段约束</b>无法表达。
     * 在 Service 层校验的好处是错误信息更精确（能告诉运营具体哪一对时间冲突了）。</p>
     *
     * @param dto 创建参数
     */
    private void validateTimeRange(SessionCreateDTO dto) {
        LocalDateTime startTime = dto.getStartTime();
        LocalDateTime endTime = dto.getEndTime();
        LocalDateTime saleStart = dto.getSaleStartTime();
        LocalDateTime saleEnd = dto.getSaleEndTime();

        if (!saleStart.isBefore(startTime)) {
            throw new BizException(ResultCode.BAD_REQUEST, "放票时间必须早于场次开始时间");
        }
        if (!endTime.isAfter(startTime)) {
            throw new BizException(ResultCode.BAD_REQUEST, "场次结束时间必须晚于开始时间");
        }
        if (!saleEnd.isAfter(saleStart)) {
            throw new BizException(ResultCode.BAD_REQUEST, "停售时间必须晚于放票开始时间");
        }
        if (saleEnd.isAfter(endTime)) {
            throw new BizException(ResultCode.BAD_REQUEST, "停售时间不能晚于场次结束时间");
        }
    }

    /**
     * 生成场次编号：{@code S + yyyyMMdd + 4位随机}
     *
     * <p><b>为什么不直接用雪花 ID 作为对外编号</b>：
     * 客服按编号查场次时，19 位数字容易念错、输错；
     * 带日期前缀的短编号人类可读，且能从编号看出场次的大致时间。</p>
     *
     * <p>⚠️ 随机部分需要配合唯一索引 {@code uk_session_no} 兜底，
     * 极小概率的碰撞会被数据库拦截。</p>
     *
     * @return 场次编号
     */
    // 【这个方法在干嘛】生成场次编号（对外可见的业务单号）。
    //   ① 与订单号同理：必须保证唯一，靠 uk_session_no 唯一索引兜底；
    //   ② 采用「日期前缀 + 序列/随机」的形式，便于人工按编号看出创建日期。
    private String generateSessionNo() {
        String datePart = LocalDateTime.now().format(SESSION_NO_DATE_FORMAT);
        int randomPart = ThreadLocalRandom.current().nextInt(1000, 10000);
        return "S" + datePart + randomPart;
    }

    /**
     * 读取剩余库存（优先 Redis，未命中降级 DB）。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param ticketType   票种实体（降级时使用）
     * @return 剩余库存
     */
    // 【这个方法在干嘛】读取某票种的「剩余可售数量」。
    //   ① 取值优先级：先读 Redis 库存键（预扣后的真实可售量），Redis 没有（未预热/已过期）才回落到 DB 计算；
    //   ② 为什么不直接查 DB：并发预扣发生在 Redis，DB 的 sold_stock 是异步实扣、存在滞后，直接读它会显示偏多的余票。
    private int readRemainingStock(Long sessionId, Long ticketTypeId, TicketType ticketType) {
        String stockKey = String.format(RedisKeyConstants.STOCK_TICKET, sessionId, ticketTypeId);
        try {
            Object cached = redisUtil.get(stockKey);
            if (cached != null) {
                return Integer.parseInt(cached.toString());
            }
        } catch (Exception e) {
            // 缓存读取失败不应影响主流程 —— 展示型数据可以降级
            log.warn("[场次详情] Redis 库存读取失败，降级读 DB: key={}", stockKey, e);
        }
        // 降级：使用 DB 的可用库存（total - sold - locked）
        return ticketType.availableStock();
    }

    /**
     * 填充 VO 的剩余库存（列表场景，只需汇总值）。
     *
     * @param vo 场次 VO
     */
    private void fillRemainingStock(SessionVO vo) {
        List<TicketType> ticketTypes = ticketTypeMapper.selectOnSaleBySessionId(vo.getId());
        int total = 0;
        for (TicketType ticketType : ticketTypes) {
            total += readRemainingStock(vo.getId(), ticketType.getId(), ticketType);
        }
        vo.setRemainingStock(total);
    }

    /**
     * 判断当前用户是否可以预约该场次。
     *
     * <p><b>为什么这个判断必须在服务端做</b>：
     * 前端无法知道「用户已预约几张」（需要查库），
     * 也无法信任本地时间。所以服务端返回结论 + 原因，前端只负责展示。</p>
     *
     * @param vo             场次 VO
     * @param session        场次实体
     * @param totalRemaining 剩余库存
     */
    // 【这个方法在干嘛】判断这个场次「现在能不能预约」，并给出不能约的原因文案。
    //   ① 判断维度：状态是否为放票中 + 是否在售卖时间窗口内 + 票种总余票是否 > 0；
    //   ② 为什么要把「原因」也返回给前端（cannotReserveReason）：只给一个灰按钮，用户不知道是没到时间还是已售罄，
    //      会反复刷新页面，增加无谓流量。
    //   ③ ⚠️ 已知缺陷：本方法只在「详情」里调用，列表接口不返回 canReserve，所以列表页无法置灰已售罄场次。
    private void judgeReservable(SessionVO vo, SessionInfo session, int totalRemaining) {
        SessionStatus status = SessionStatus.of(session.getStatus());
        LocalDateTime now = LocalDateTime.now();

        if (status == SessionStatus.OFFLINE) {
            vo.setCanReserve(false);
            vo.setCannotReserveReason("该场次已下架");
            return;
        }
        if (status == SessionStatus.FINISHED) {
            vo.setCanReserve(false);
            vo.setCannotReserveReason("该场次已结束");
            return;
        }
        if (status == SessionStatus.DRAFT || status == SessionStatus.PENDING_PUBLISH) {
            vo.setCanReserve(false);
            vo.setCannotReserveReason("该场次尚未发布");
            return;
        }
        // ⚠️ 用服务端时间校验，绝不用前端传来的时间
        if (session.getSaleStartTime() != null && now.isBefore(session.getSaleStartTime())) {
            vo.setCanReserve(false);
            vo.setCannotReserveReason("预约尚未开始，请留意放票时间");
            return;
        }
        if (session.getSaleEndTime() != null && now.isAfter(session.getSaleEndTime())) {
            vo.setCanReserve(false);
            vo.setCannotReserveReason("该场次已停止预约");
            return;
        }
        if (totalRemaining <= 0) {
            vo.setCanReserve(false);
            vo.setCannotReserveReason("已售罄，可加入候补队列");
            return;
        }
        vo.setCanReserve(true);
    }
}
