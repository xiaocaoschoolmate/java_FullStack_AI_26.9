-- =====================================================================================
--  AI智能客服 + 高并发预约双核平台 —— 数据库结构初始化脚本
-- =====================================================================================
--  执行方式：
--    方式一（推荐）：docker compose up -d  —— MySQL 容器首次启动时自动执行
--    方式二（手动）：mysql -uroot -p < sql/01-schema.sql
--
--  ⚠️ 重要约定
--    1. 所有表统一包含 5 个公共字段：id / create_time / update_time / deleted / version
--       （对应 Java 侧的 BaseEntity，由 MyMetaObjectHandler 自动填充）
--    2. 状态类字段一律用 TINYINT 数字码而非 VARCHAR 枚举字符串
--       理由：存储与索引体积、比较开销、状态区间查询、文案演进零成本（共 8 条，详见 OrderStatus 类注释）
--    3. 金额类字段一律用 INT 存「分」，绝不用 FLOAT/DOUBLE
--       理由：浮点数无法精确表示 0.1 这类十进制小数，资金场景不可接受
--    4. 时间类字段用 DATETIME（不用 TIMESTAMP）
--       理由：TIMESTAMP 有 2038 年上限，且会随会话时区变化
--    5. 所有表用 InnoDB（支持事务与行锁）+ utf8mb4（完整支持 emoji 与生僻字）
--
--  ⚠️ 索引设计总原则
--    · 高频查询的 WHERE 条件字段必须建索引，且遵循「最左前缀」原则
--    · 区分度低的字段（如 status 只有几个值）不单独建索引，需与其他字段组合
--    · 覆盖索引（索引包含查询所需全部列）可完全避免回表，是性能优化的重点
--    · 唯一索引不只是「约束」，更是「幂等的物理保证」—— 见各表的说明
-- =====================================================================================

-- 知识点：显式指定字符集与排序规则，避免依赖服务器默认值（不同环境可能不同）
-- utf8mb4_0900_ai_ci 是 MySQL 8.0 的默认排序规则，性能优于 utf8mb4_general_ci
CREATE DATABASE IF NOT EXISTS `smart_reserve`
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE `smart_reserve`;

-- 知识点：临时关闭外键检查，避免建表顺序导致的失败
-- ⚠️ 注意：本项目【不使用物理外键】，原因见文末「关于外键」的说明
SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;


-- =====================================================================================
--  一、用户与权限
-- =====================================================================================

-- -------------------------------------------------------------------------------------
--  t_user —— C端用户
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_user`;
CREATE TABLE `t_user`
(
    `id`              BIGINT       NOT NULL COMMENT '主键ID（雪花算法生成）',
    `mobile`          VARCHAR(20)  NOT NULL COMMENT '手机号（登录唯一标识）',
    `nickname`        VARCHAR(32)           DEFAULT NULL COMMENT '昵称',
    `avatar_url`      VARCHAR(255)          DEFAULT NULL COMMENT '头像地址',
    `status`          TINYINT      NOT NULL DEFAULT 1 COMMENT '账号状态：1正常 2冻结 3已注销',
    `risk_level`      TINYINT      NOT NULL DEFAULT 0 COMMENT '风控等级：0正常 1观察 2受限 3黑名单（>=2 时拒绝抢票）',
    `register_source` TINYINT      NOT NULL DEFAULT 1 COMMENT '注册来源：1小程序 2App 3H5',
    `last_login_time` DATETIME              DEFAULT NULL COMMENT '最后登录时间',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0未删除 1已删除',
    `version`         INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 唯一索引：手机号是登录唯一标识，必须唯一
    -- ⚠️ 为什么不加 deleted 列做「逻辑删除下的唯一」：
    --    加 deleted 后，两条已删除记录（deleted 都为 1）会互相冲突。
    --    正确做法是「注销时改写手机号」为 13800000000_del_{时间戳}，
    --    这样既保留了历史数据，又释放了手机号。
    UNIQUE KEY `uk_mobile` (`mobile`),
    -- 组合索引：运营查「近 N 天新增的冻结用户」
    -- ⚠️ 为什么不给 status 单独建索引：区分度只有 3 个值，
    --    优化器通常认为全表扫描更快，单列索引会被忽略
    KEY `idx_status_create` (`status`, `create_time`),
    KEY `idx_risk_level` (`risk_level`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='C端用户表';


-- -------------------------------------------------------------------------------------
--  t_ops_user —— 运营账号
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ops_user`;
CREATE TABLE `t_ops_user`
(
    `id`              BIGINT       NOT NULL COMMENT '主键ID',
    `username`        VARCHAR(32)  NOT NULL COMMENT '登录用户名',
    `password_hash`   VARCHAR(100) NOT NULL COMMENT 'BCrypt 加密后的密码（绝不存明文/MD5）',
    `real_name`       VARCHAR(32)           DEFAULT NULL COMMENT '真实姓名（审计日志展示用）',
    `role`            TINYINT      NOT NULL DEFAULT 2 COMMENT '角色：1超管 2运营 3客服 4只读',
    `status`          TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：1启用 0禁用',
    `last_login_time` DATETIME              DEFAULT NULL COMMENT '最后登录时间',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`         INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_username` (`username`),
    KEY `idx_role_status` (`role`, `status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='运营账号表';


-- -------------------------------------------------------------------------------------
--  t_audit_log —— 操作审计日志
-- -------------------------------------------------------------------------------------
--  设计要点：出事故时能回答「是谁在什么时候改了什么」，改前改后的快照都要留
--  ⚠️ 审计日志是「不可篡改的旁路记录」，写失败不应影响业务（异步写 + 失败降级到本地文件）
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_audit_log`;
CREATE TABLE `t_audit_log`
(
    `id`           BIGINT       NOT NULL COMMENT '主键ID',
    `ops_user_id`  BIGINT       NOT NULL COMMENT '操作人（运营账号ID）',
    `ops_user_name` VARCHAR(32)          DEFAULT NULL COMMENT '操作人姓名（冗余，审计日志必须可读）',
    `action`       VARCHAR(64)  NOT NULL COMMENT '动作标识，如 SESSION_PUBLISH / ORDER_FORCE_CANCEL',
    `target_type`  VARCHAR(32)           DEFAULT NULL COMMENT '操作对象类型，如 SESSION / ORDER',
    `target_id`    BIGINT                DEFAULT NULL COMMENT '操作对象ID',
    `before_json`  JSON                  DEFAULT NULL COMMENT '变更前快照（JSON）',
    `after_json`   JSON                  DEFAULT NULL COMMENT '变更后快照（JSON）',
    `ip`           VARCHAR(45)           DEFAULT NULL COMMENT '操作IP（支持IPv6，故用45位）',
    `result`       TINYINT      NOT NULL DEFAULT 1 COMMENT '操作结果：1成功 0失败',
    `error_msg`    VARCHAR(500)          DEFAULT NULL COMMENT '失败原因',
    `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '操作时间',
    `update_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`      TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`      INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 查「某人干了什么」
    KEY `idx_ops_user_create` (`ops_user_id`, `create_time`),
    -- 查「某场次/某订单被谁改过」—— 类型 + ID 组合定位
    KEY `idx_target` (`target_type`, `target_id`),
    KEY `idx_action_create` (`action`, `create_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='运营操作审计日志';


-- =====================================================================================
--  二、场次与票种
-- =====================================================================================

-- -------------------------------------------------------------------------------------
--  t_session —— 预约场次（业务顶层实体）
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_session`;
CREATE TABLE `t_session`
(
    `id`              BIGINT       NOT NULL COMMENT '主键ID',
    `session_no`      VARCHAR(32)  NOT NULL COMMENT '场次编号（对外展示，如 S20260916A001）',
    `title`           VARCHAR(128) NOT NULL COMMENT '场次标题',
    `cover_url`       VARCHAR(255)          DEFAULT NULL COMMENT '封面图地址',
    `category`        TINYINT      NOT NULL DEFAULT 1 COMMENT '类目：1体检 2疫苗 3景区 4考场 5政务 6餐饮',
    `venue_name`      VARCHAR(128) NOT NULL COMMENT '场馆名称',
    `address`         VARCHAR(255)          DEFAULT NULL COMMENT '详细地址',
    `start_time`      DATETIME     NOT NULL COMMENT '场次开始时间（决定退款截止与核销窗口）',
    `end_time`        DATETIME     NOT NULL COMMENT '场次结束时间',
    `sale_start_time` DATETIME     NOT NULL COMMENT '放票开始时间（预约链路的时间基准）',
    `sale_end_time`   DATETIME     NOT NULL COMMENT '停售时间',
    `total_stock`     INT          NOT NULL DEFAULT 0 COMMENT '总库存（冗余汇总值，仅列表展示用）',
    `per_user_limit`  TINYINT      NOT NULL DEFAULT 2 COMMENT '每人限购数（场次级默认值，可被票种覆盖）',
    `status`          TINYINT      NOT NULL DEFAULT 0 COMMENT '状态：0草稿 10待发布 20已发布 30放票中 40已售罄 50已结束 60已下架',
    `rule_json`       JSON                  DEFAULT NULL COMMENT '预约规则快照，如 {"needRealName":true,"arriveAheadMinutes":30}',
    `create_by`       BIGINT                DEFAULT NULL COMMENT '创建人（运营账号ID）',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`         INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号（防运营并发编辑互相覆盖）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_session_no` (`session_no`),
    -- 【定时任务专用】扫描「待放票场次」：WHERE status=20 AND sale_start_time <= now()
    -- 该任务每 10 秒执行一次，必须走索引，否则全表扫描持续消耗 DB 资源
    KEY `idx_status_sale_start` (`status`, `sale_start_time`),
    -- 【C端列表】「即将开始的场次」+ 状态过滤 + 时间排序
    -- status 前缀定位状态，start_time 用于排序，可避免 filesort
    KEY `idx_status_start_time` (`status`, `start_time`),
    -- 【按类目筛选】类目区分度高，放最左
    KEY `idx_category_status_start` (`category`, `status`, `start_time`)
    -- ⚠️ 为什么不为 venue_name 建索引：重复率高且是模糊查询场景，
    --    单独建索引收益极低。全文检索需求应交给 ES
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='预约场次表';


-- -------------------------------------------------------------------------------------
--  t_ticket_type —— 票种（库存预扣与扣减的真实维度）
-- -------------------------------------------------------------------------------------
--  ⚠️ 库存为什么是「票种级」而非「场次级」：
--     限购、价格、退款规则都挂在票种上，场次级无法表达「成人票没了但儿童票还有」
--     场次的 total_stock 只是「各票种库存之和」的展示视图
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ticket_type`;
CREATE TABLE `t_ticket_type`
(
    `id`             BIGINT       NOT NULL COMMENT '主键ID',
    `session_id`     BIGINT       NOT NULL COMMENT '所属场次ID',
    `name`           VARCHAR(64)  NOT NULL COMMENT '票种名称，如 成人票',
    `code`           VARCHAR(32)           DEFAULT NULL COMMENT '票种编码，如 ADULT',
    `price_cent`     INT          NOT NULL DEFAULT 0 COMMENT '单价（单位：分，绝不用浮点）',
    `total_stock`    INT          NOT NULL DEFAULT 0 COMMENT '总库存',
    `sold_stock`     INT          NOT NULL DEFAULT 0 COMMENT '已售库存（DB 侧最终一致）',
    `locked_stock`   INT          NOT NULL DEFAULT 0 COMMENT '预扣中库存（对账用：Redis已扣但DB未确认的量）',
    `per_user_limit` TINYINT      NOT NULL DEFAULT 2 COMMENT '每人限购数（覆盖场次级默认值）',
    `ticket_kind`    TINYINT      NOT NULL DEFAULT 2 COMMENT '票种类型：1免费 2付费 3可退 4会员专享 5凭证兑换',
    `spec_json`      JSON                  DEFAULT NULL COMMENT '票种差异化规则，如 {"kind":"REFUNDABLE","refundDeadlineHours":24}',
    `status`         TINYINT      NOT NULL DEFAULT 1 COMMENT '上架状态：1上架 0下架',
    `create_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`        TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`        INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 业务唯一：同一场次下票种名不可重复（防运营误操作）
    UNIQUE KEY `uk_session_name` (`session_id`, `name`),
    -- 场次详情页查「该场次所有上架票种」，一个场次票种通常 < 10 条
    KEY `idx_session_status` (`session_id`, `status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='票种表（库存的真实维度）';

-- ⚠️⚠️ 库存扣减的核心 SQL（理解它才能理解「为什么不超卖」）：
--
--   UPDATE t_ticket_type
--   SET sold_stock = sold_stock + #{qty}, version = version + 1
--   WHERE id = #{id}
--     AND total_stock - sold_stock - locked_stock >= #{qty};
--
--   ❌ 绝不能「先 SELECT 查库存，再 UPDATE 扣减」：
--      线程A: SELECT → 可用 1
--      线程B: SELECT → 可用 1     ← 两个线程都读到 1
--      两个 UPDATE 都执行 → 卖了 2 张，但只有 1 张 → 超卖
--
--   ✅ 把校验条件写进 WHERE，由 InnoDB 行锁保证原子性：
--      两个 UPDATE 串行执行，第二个执行时条件已不满足 → 影响行数 0 → 业务拒绝


-- =====================================================================================
--  三、预约核心（本项目最重要的部分）
-- =====================================================================================

-- -------------------------------------------------------------------------------------
--  t_reservation_order —— 预约单（核心表，状态机宿主）
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_reservation_order`;
CREATE TABLE `t_reservation_order`
(
    `id`                 BIGINT       NOT NULL COMMENT '主键ID（雪花算法）',
    `order_no`           VARCHAR(32)  NOT NULL COMMENT '对外订单号，如 R202609161830001234',
    `user_id`            BIGINT       NOT NULL COMMENT '下单用户ID',
    `session_id`         BIGINT       NOT NULL COMMENT '场次ID',
    `session_start_time` DATETIME              DEFAULT NULL COMMENT '场次开始时间（冗余快照，列表排序用）',
    `ticket_type_id`     BIGINT       NOT NULL COMMENT '票种ID',
    `ticket_type_name`   VARCHAR(64)           DEFAULT NULL COMMENT '票种名称（快照，票种改名不影响历史订单）',
    `quantity`           TINYINT      NOT NULL DEFAULT 1 COMMENT '预约数量',
    `unit_price_cent`    INT          NOT NULL DEFAULT 0 COMMENT '下单时单价（分，快照）',
    `total_amount_cent`  INT          NOT NULL DEFAULT 0 COMMENT '应付总额（分，快照）',
    `status`             TINYINT      NOT NULL DEFAULT 0 COMMENT '状态码：0已受理 10待支付 20支付中 30已支付 40已核销 50已取消 60超时关闭 70退款中 80已退款 90异常',
    `request_id`         VARCHAR(64)           DEFAULT NULL COMMENT '幂等号（客户端生成的UUID）',
    `expire_time`        DATETIME              DEFAULT NULL COMMENT '支付截止时间（出票完成时间 + 15分钟）',
    `pay_time`           DATETIME              DEFAULT NULL COMMENT '支付成功时间',
    `cancel_time`        DATETIME              DEFAULT NULL COMMENT '取消时间',
    `cancel_reason`      TINYINT               DEFAULT NULL COMMENT '取消原因：1用户取消 2超时 3运营取消 4支付失败 5风控拦截 6系统异常',
    `source`             TINYINT      NOT NULL DEFAULT 1 COMMENT '来源渠道：1小程序 2App 3H5 4运营代下单',
    `remark`             VARCHAR(255)          DEFAULT NULL COMMENT '备注',
    `create_time`        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`            TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除（⚠️ 订单是财务凭证，只逻辑删除）',
    `version`            INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_order_no` (`order_no`),
    -- 【幂等第二道防线】Redis 挂了也不会重复下单
    UNIQUE KEY `uk_request_id` (`request_id`),
    -- 【最高频 C 端查询】「我的预约」列表
    -- user_id 定位用户 → status 过滤（待支付 tab）→ create_time 倒序
    -- 三列覆盖后可完全避免回表排序
    KEY `idx_user_status_create` (`user_id`, `status`, `create_time`),
    -- 【运营统计】某场次各状态订单数
    KEY `idx_session_status` (`session_id`, `status`),
    -- 【超时兜底扫描】每 1 分钟执行：WHERE status=10 AND expire_time < now()
    -- status 前缀把扫描范围压到最小，expire_time 用于范围过滤与排序
    KEY `idx_status_expire` (`status`, `expire_time`),
    -- 【运营按时间范围导出】
    KEY `idx_create_time` (`create_time`),
    KEY `idx_user_create` (`user_id`, `create_time`)
    -- ⚠️ 分表预留：未来按 user_id % 16 分表，或按 create_time 月分表。
    --    MVP 不分表，但表设计时已固定分片键，迁移成本可控
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='预约单表（核心）';

-- ⚠️⚠️ 状态机 CAS 更新（所有状态变更必须走这个模式）：
--
--   UPDATE t_reservation_order
--   SET status = #{to}, version = version + 1, update_time = NOW()
--   WHERE id = #{id} AND status = #{from};
--   -- 影响行数 = 0 → 并发冲突，直接返回，不重复执行副作用（如回补库存）
--
--   ⚠️ 为什么用 status 而不是 version 做 CAS 条件：
--      「状态」本身就是最精确的并发控制条件，语义比版本号清晰得多。
--      WHERE status = 10 一眼看出「只有待支付才能被取消」；
--      WHERE version = 3 需要回溯上下文才知道意图


-- -------------------------------------------------------------------------------------
--  t_user_session_quota —— 用户-场次限购额度
-- -------------------------------------------------------------------------------------
--  ⚠️ 为什么必须有这张独立的计数表（不能在订单表上加唯一约束）：
--     · 唯一索引只能表达「唯一」或「不唯一」，无法表达「最多 N 条」
--     · 更无法表达「只有有效订单才计数、取消后额度要释放」
--     · 用 SELECT COUNT(*) 则有两个问题：大表 COUNT 慢 + 并发下都读到 0 → 限购失效
--  ✅ 正解：独立计数表 + 条件更新
--     UPDATE t_user_session_quota
--     SET used_count = used_count + #{qty}, version = version + 1
--     WHERE user_id = #{uid} AND session_id = #{sid}
--       AND used_count + #{qty} <= limit_count;
--     -- 影响行数 = 0 → 超出限购
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_user_session_quota`;
CREATE TABLE `t_user_session_quota`
(
    `id`          BIGINT   NOT NULL COMMENT '主键ID',
    `user_id`     BIGINT   NOT NULL COMMENT '用户ID',
    `session_id`  BIGINT   NOT NULL COMMENT '场次ID',
    `used_count`  TINYINT  NOT NULL DEFAULT 0 COMMENT '已占用数量（⚠️ 包含未支付订单，取消/超时才释放）',
    `limit_count` TINYINT  NOT NULL DEFAULT 2 COMMENT '限购上限（快照，运营中途调限购不影响已下单用户）',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`     TINYINT  NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`     INT      NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 唯一索引：一个用户在一个场次只有一条额度记录
    -- 该索引同时是「并发 INSERT 只成功一次」的保证（捕获 DuplicateKeyException 后改为 UPDATE）
    UNIQUE KEY `uk_user_session` (`user_id`, `session_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='用户-场次限购额度表';


-- -------------------------------------------------------------------------------------
--  t_order_ticket —— 票券明细（出票产物）
-- -------------------------------------------------------------------------------------
--  ⚠️ 为什么订单与票券必须分表：
--     ① 一个订单可含 2 张票（一对多）
--     ② 【关键】核销是「票级」动作。合表会导致「部分核销」（2张票用了1张）无法表达
--     ③ 限购从 2 张改成 3 张时，合表需要改表结构加字段
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_order_ticket`;
CREATE TABLE `t_order_ticket`
(
    `id`              BIGINT      NOT NULL COMMENT '主键ID',
    `order_id`        BIGINT      NOT NULL COMMENT '所属订单ID',
    `order_no`        VARCHAR(32) NOT NULL COMMENT '所属订单号（冗余，核销时直接定位）',
    `ticket_no`       VARCHAR(40) NOT NULL COMMENT '票号（唯一）',
    `qr_code`         VARCHAR(255)         DEFAULT NULL COMMENT '核销二维码内容（含签名，防伪造）',
    `user_id`         BIGINT      NOT NULL COMMENT '用户ID（冗余，用于「我的票券」查询）',
    `session_id`      BIGINT      NOT NULL COMMENT '场次ID（冗余，用于按场次统计核销率）',
    `ticket_type_id`  BIGINT      NOT NULL COMMENT '票种ID（冗余）',
    `seat_no`         VARCHAR(32)          DEFAULT NULL COMMENT '座位号',
    `status`          TINYINT     NOT NULL DEFAULT 1 COMMENT '票券状态：1未核销 2已核销 3已作废',
    `check_in_time`   DATETIME             DEFAULT NULL COMMENT '核销时间',
    `check_in_by`     BIGINT               DEFAULT NULL COMMENT '核销操作人ID（现场检票员）',
    `create_time`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '出票时间',
    `update_time`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`         INT         NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 【出票幂等的物理载体】MQ 重复消费时，第二次插入会因唯一键冲突失败，
    -- 捕获该异常并忽略即可 —— 比「先查再插」可靠得多（后者在并发下会双双通过）
    UNIQUE KEY `uk_ticket_no` (`ticket_no`),
    KEY `idx_order_id` (`order_id`),
    KEY `idx_user_status` (`user_id`, `status`),
    KEY `idx_session_status` (`session_id`, `status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='票券明细表';

-- ⚠️⚠️ 核销 CAS（防重复核销）：
--   UPDATE t_order_ticket
--   SET status = 2, check_in_time = NOW(), check_in_by = #{by}
--   WHERE id = #{id} AND status = 1;
--   -- 影响行数 = 0 → 已被核销（用户重复出示 / 检票员误点 / 多设备并发扫码）


-- -------------------------------------------------------------------------------------
--  t_payment_record —— 支付流水
-- -------------------------------------------------------------------------------------
--  ⚠️ 为什么独立于订单表：
--     ① 语义不同：订单 = 业务状态（预约成不成立），流水 = 资金状态（钱收没收到）
--     ② 数量关系不同：1 条订单可能 N 条流水（失败后重试）
--     ③ 【关键】uk_out_trade_no 是支付回调幂等的物理载体
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_payment_record`;
CREATE TABLE `t_payment_record`
(
    `id`               BIGINT      NOT NULL COMMENT '主键ID',
    `out_trade_no`     VARCHAR(64) NOT NULL COMMENT '我方支付单号（唯一）',
    `order_no`         VARCHAR(32) NOT NULL COMMENT '关联预约单号',
    `channel`          TINYINT     NOT NULL DEFAULT 3 COMMENT '支付渠道：1微信 2支付宝 3模拟支付',
    `amount_cent`      INT         NOT NULL DEFAULT 0 COMMENT '支付金额（分）',
    `status`           TINYINT     NOT NULL DEFAULT 0 COMMENT '状态：0待支付 1成功 2失败 3已退款',
    `channel_trade_no` VARCHAR(64)          DEFAULT NULL COMMENT '渠道流水号（退款时需要）',
    `notify_time`      DATETIME             DEFAULT NULL COMMENT '回调通知时间',
    `raw_notify`       TEXT                 DEFAULT NULL COMMENT '原始回调报文（对账与纠纷取证）',
    `fail_reason`      VARCHAR(255)         DEFAULT NULL COMMENT '失败原因',
    `create_time`      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`          TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`          INT         NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 【支付回调幂等的物理载体】
    -- 渠道会重复推送回调（未及时收到 200 就重推，最多 8 次）。
    -- 处理逻辑：尝试 INSERT，捕获 DuplicateKeyException → 说明已处理过 → 直接返回 success
    -- ⚠️ 这比「先查询再插入」可靠：后者在并发重推下两个线程可能都查到「不存在」
    UNIQUE KEY `uk_out_trade_no` (`out_trade_no`),
    KEY `idx_order_no` (`order_no`),
    -- 【对账任务】扫「长时间待支付」的流水，主动查询渠道确认真实状态
    KEY `idx_status_create` (`status`, `create_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='支付流水表';


-- -------------------------------------------------------------------------------------
--  t_waitlist —— 候补队列
-- -------------------------------------------------------------------------------------
--  ⚠️ DB 表 + Redis ZSet 双写：
--     Redis ZSet 负责「性能」（ZPOPMIN 取队首，O(logN) 且原子）
--     MySQL 表负责「可靠性」（Redis 可能因主从切换/内存淘汰丢数据）
--     双写顺序：先写 DB，成功后再写 Redis。若 Redis 写失败，由对账任务从 DB 重建
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_waitlist`;
CREATE TABLE `t_waitlist`
(
    `id`             BIGINT   NOT NULL COMMENT '主键ID',
    `session_id`     BIGINT   NOT NULL COMMENT '场次ID',
    `ticket_type_id` BIGINT   NOT NULL COMMENT '票种ID',
    `user_id`        BIGINT   NOT NULL COMMENT '用户ID',
    `seq`            BIGINT   NOT NULL COMMENT '排队序号（毫秒时间戳，同时作为 Redis ZSet 的 score）',
    `status`         TINYINT  NOT NULL DEFAULT 1 COMMENT '状态：1排队中 2已递补待支付 3已成功 4已过期 5已放弃',
    `notify_time`    DATETIME          DEFAULT NULL COMMENT '递补通知时间',
    `expire_time`    DATETIME          DEFAULT NULL COMMENT '递补后支付截止时间（超时则顺延下一位）',
    `order_no`       VARCHAR(32)       DEFAULT NULL COMMENT '候补成功生成的订单号',
    `create_time`    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '加入候补时间',
    `update_time`    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`        TINYINT  NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`        INT      NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 防重复候补。⚠️ 候补过期后重新加入时，应 UPDATE 复用该行（重置 seq 与 status），
    -- 而不是 INSERT 新行（否则会触发唯一键冲突）
    UNIQUE KEY `uk_session_tt_user` (`session_id`, `ticket_type_id`, `user_id`),
    -- 【递补取队首】四列覆盖查询，零回表：
    --   WHERE session_id=? AND ticket_type_id=? AND status=1 ORDER BY seq ASC LIMIT 1
    KEY `idx_session_tt_status_seq` (`session_id`, `ticket_type_id`, `status`, `seq`),
    -- 【递补超时兜底任务】扫 status=2 且 expire_time < now()
    KEY `idx_status_expire` (`status`, `expire_time`),
    KEY `idx_user_id` (`user_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='候补队列表';


-- -------------------------------------------------------------------------------------
--  t_idempotent_record —— 幂等记录
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_idempotent_record`;
CREATE TABLE `t_idempotent_record`
(
    `id`          BIGINT       NOT NULL COMMENT '主键ID',
    `biz_type`    VARCHAR(32)  NOT NULL COMMENT '业务类型（幂等命名空间），如 RESERVATION_SUBMIT',
    `biz_key`     VARCHAR(128) NOT NULL COMMENT '幂等键，通常为 userId:requestId',
    `result_json` JSON                  DEFAULT NULL COMMENT '首次执行的返回结果（重放时原样返回）',
    `expire_time` DATETIME              DEFAULT NULL COMMENT '过期时间（用于定期清理，避免表无限膨胀）',
    `create_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`     TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`     INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 【幂等第二道防线】Redis 挂了也不会重复下单
    UNIQUE KEY `uk_biz_type_key` (`biz_type`, `biz_key`),
    -- 清理任务：删除过期记录
    KEY `idx_expire_time` (`expire_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='幂等记录表';

-- ⚠️ 为什么要保存 result_json（首次执行结果）：
--    重复请求不应返回「请勿重复提交」这种错误 —— 用户的真实意图是「我要预约」，
--    而预约已经成功了。返回首次结果（订单号）才是正确的用户体验：
--    用户连点两次，两次都看到同一个订单号，心里是踏实的。


-- -------------------------------------------------------------------------------------
--  t_outbox_message —— 本地消息表（Outbox 模式，最终一致性的基石）
-- -------------------------------------------------------------------------------------
--  ⚠️ 解决的问题：MQ 发送是网络操作，无法与数据库事务原子。
--     ❌ 先写库再发MQ → 服务宕机则消息永远发不出去 → 订单存在但永不流转
--     ❌ 先发MQ再写库 → 消费者拿到消息却没有订单
--     ❌ 用 Seata 分布式事务 → 性能损耗大、组件复杂，对「秒级最终一致可接受」的场景过度设计
--     ✅ 本地消息表：订单写入 + 消息写入在【同一个本地事务】中，要么都成功要么都失败；
--        再由独立线程轮询投递，投递失败则重试。
--        这是不引入分布式事务框架就能解决一致性问题的标准做法。
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_outbox_message`;
CREATE TABLE `t_outbox_message`
(
    `id`              BIGINT       NOT NULL COMMENT '主键ID',
    `biz_type`        VARCHAR(32)  NOT NULL COMMENT '业务类型，如 ORDER_ISSUE / ORDER_DELAY',
    `biz_id`          BIGINT                DEFAULT NULL COMMENT '业务主键（通常是订单ID）',
    `exchange`        VARCHAR(64)  NOT NULL COMMENT '目标交换机',
    `routing_key`     VARCHAR(64)  NOT NULL COMMENT '路由键',
    `payload`         JSON         NOT NULL COMMENT '消息体（JSON）',
    `status`          TINYINT      NOT NULL DEFAULT 0 COMMENT '投递状态：0待投递 1已投递 2已消费 3投递失败',
    `retry_count`     TINYINT      NOT NULL DEFAULT 0 COMMENT '已重试次数',
    `next_retry_time` DATETIME     NOT NULL COMMENT '下次重试时间（指数退避计算）',
    `last_error`      VARCHAR(500)          DEFAULT NULL COMMENT '最后一次失败原因',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`         INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 【投递线程核心查询】每 1 秒执行：WHERE status=0 AND next_retry_time <= now() ORDER BY id LIMIT N
    -- ⚠️ 为什么 ORDER BY id ASC：保证同一订单的操作按顺序投递
    -- ⚠️ 为什么带 LIMIT：故障积压后一次查出百万条会 OOM
    KEY `idx_status_next_retry` (`status`, `next_retry_time`),
    KEY `idx_biz` (`biz_type`, `biz_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='本地消息表（Outbox）';

-- ⚠️ Outbox 表必须有清理策略：已成功投递的消息定期归档删除，
--    否则这张表会无限膨胀，拖慢轮询查询（建议保留 7 天）


-- -------------------------------------------------------------------------------------
--  t_stock_flow —— 库存流水（库存可审计的唯一依据）
-- -------------------------------------------------------------------------------------
--  ⚠️ 为什么必须记流水（面试官问「你怎么证明没有超卖」时，这是唯一的硬证据）：
--     ❌ 只答「我用了 Redis Lua，是原子的」→ 只是论证，没有证据
--     ✅ 答「我有库存流水表，可以用 SQL 断言验证」→ 可执行的证据
--        SELECT COALESCE(SUM(CASE WHEN change_type=3 THEN change_num ELSE 0 END),0)
--             - COALESCE(SUM(CASE WHEN change_type=4 THEN change_num ELSE 0 END),0)
--        FROM t_stock_flow WHERE session_id=? AND ticket_type_id=?;
--        -- 该值必须恒等于 t_ticket_type.sold_stock，且 <= total_stock
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_stock_flow`;
CREATE TABLE `t_stock_flow`
(
    `id`             BIGINT       NOT NULL COMMENT '主键ID',
    `biz_no`         VARCHAR(64)           DEFAULT NULL COMMENT '关联业务单号（订单号/请求号）',
    `session_id`     BIGINT       NOT NULL COMMENT '场次ID',
    `ticket_type_id` BIGINT       NOT NULL COMMENT '票种ID',
    `change_type`    TINYINT      NOT NULL COMMENT '变更类型：1预扣(Redis) 2释放(Redis) 3扣减(DB) 4回补(DB)',
    `change_num`     INT          NOT NULL COMMENT '变更数量（正增负减）',
    `before_stock`   INT                   DEFAULT NULL COMMENT '变更前库存（冗余，回溯时不依赖累加）',
    `after_stock`    INT                   DEFAULT NULL COMMENT '变更后库存',
    `remark`         VARCHAR(255)          DEFAULT NULL COMMENT '变更说明（便于人工排查）',
    `create_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`        TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`        INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 【按票种追溯库存变更链】排查「幽灵库存」时逐笔核对
    KEY `idx_session_tt_create` (`session_id`, `ticket_type_id`, `create_time`),
    KEY `idx_biz_no` (`biz_no`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='库存流水表（对账与审计）';


-- =====================================================================================
--  四、AI 智能客服
-- =====================================================================================

-- -------------------------------------------------------------------------------------
--  t_ai_document —— 知识文档
-- -------------------------------------------------------------------------------------
--  ⚠️ doc_version / current_version 的设计意图（「蓝绿发布」思想）：
--     文档更新要重建全部向量。若直接覆盖，重建期间用户会检索到「半新半旧」的知识，
--     答案自相矛盾。用版本号实现「新版本先写完 → 原子切换」，切换前的查询完全不受影响，
--     同时保留旧版本 chunk 以支持一键回滚。
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ai_document`;
CREATE TABLE `t_ai_document`
(
    `id`              BIGINT       NOT NULL COMMENT '主键ID',
    `title`           VARCHAR(128) NOT NULL COMMENT '文档标题',
    `file_name`       VARCHAR(255)          DEFAULT NULL COMMENT '原始文件名',
    `file_url`        VARCHAR(500)          DEFAULT NULL COMMENT '文件访问地址',
    `file_type`       VARCHAR(16)           DEFAULT NULL COMMENT '文件类型：pdf/md/txt/docx',
    `doc_version`     INT          NOT NULL DEFAULT 0 COMMENT '最新构建版本号（重建时递增）',
    `current_version` INT          NOT NULL DEFAULT 0 COMMENT '当前生效版本号（对外检索使用）',
    `chunk_count`     INT          NOT NULL DEFAULT 0 COMMENT '切分块数',
    `status`          TINYINT      NOT NULL DEFAULT 0 COMMENT '状态：0待处理 10解析中 20向量化中 30已生效 40失败 50已下线',
    `error_msg`       VARCHAR(500)          DEFAULT NULL COMMENT '失败原因（供运营排查）',
    `upload_by`       BIGINT                DEFAULT NULL COMMENT '上传人（运营账号ID）',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`         INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 运营查「处理失败的文档」并重试
    KEY `idx_status_create` (`status`, `create_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='AI知识文档表';


-- -------------------------------------------------------------------------------------
--  t_ai_document_chunk —— 文档分块（RAG 检索的最小单位）
-- -------------------------------------------------------------------------------------
--  ⚠️ 为什么向量不直接存 MySQL：
--     MySQL 8 无原生向量索引，只能暴力计算余弦相似度（O(N)），10 万块规模下单次查询数百毫秒。
--     专用向量库有 HNSW/IVF 近似最近邻索引，毫秒级返回。
--  ✅ 职责分离：
--     向量库存 { vector_id : [0.12, -0.34, ...] }，负责「相似度检索」
--     MySQL 存 { chunk_id, content, vector_id, metadata }，负责「原文与元数据」
--     检索流程：向量库返回 vector_id 列表 → 用 vector_id 回 MySQL 查原文
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ai_document_chunk`;
CREATE TABLE `t_ai_document_chunk`
(
    `id`            BIGINT      NOT NULL COMMENT '主键ID',
    `doc_id`        BIGINT      NOT NULL COMMENT '所属文档ID',
    `doc_version`   INT         NOT NULL DEFAULT 0 COMMENT '所属文档版本号（检索时按生效版本过滤）',
    `chunk_index`   INT         NOT NULL DEFAULT 0 COMMENT '块序号（同版本内递增）',
    `content`       TEXT        NOT NULL COMMENT '分块原文（用于展示引用出处）',
    `token_count`   INT         NOT NULL DEFAULT 0 COMMENT 'token数量（控制 Prompt 上下文预算）',
    `vector_id`     VARCHAR(64)          DEFAULT NULL COMMENT '向量库中的主键（反向映射）',
    `metadata_json` JSON                 DEFAULT NULL COMMENT '元数据：标题路径、页码、章节',
    `status`        TINYINT     NOT NULL DEFAULT 1 COMMENT '块状态：1有效 0失效（旧版本）',
    `create_time`   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`       TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`       INT         NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 【重建/回滚】按文档+版本查全部块，三列覆盖零回表
    KEY `idx_doc_id_version` (`doc_id`, `doc_version`, `chunk_index`),
    -- 【向量检索后回查原文】向量库返回 vectorId 列表后批量 IN 查询
    KEY `idx_vector_id` (`vector_id`),
    KEY `idx_status` (`status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='文档分块表';

-- ⚠️ 分块为什么要设置 overlap（重叠）：
--   不重叠（错误）：
--     块1: "...需要携带身份证、医保卡。请提前 30 分钟到达，"
--     块2: "迟到超过 15 分钟视为放弃。空腹要求：..."
--     → 用户问「体检要带什么」，命中块1，但「提前 30 分钟」恰好被切在边界上，语义不完整
--   有重叠（正确，overlap=128 token）：关键信息在至少一个块中完整出现
--   ⚠️ 代价是存储与向量化量增加约 overlap/chunkSize（128/512 = 25%），完全值得


-- -------------------------------------------------------------------------------------
--  t_ai_chat_session —— AI 会话
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ai_chat_session`;
CREATE TABLE `t_ai_chat_session`
(
    `id`          BIGINT      NOT NULL COMMENT '主键ID',
    `user_id`     BIGINT               DEFAULT NULL COMMENT '用户ID（游客可为空）',
    `title`       VARCHAR(64)          DEFAULT NULL COMMENT '会话标题（取首问前20字）',
    `msg_count`   INT         NOT NULL DEFAULT 0 COMMENT '消息数',
    `create_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`     TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`     INT         NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    KEY `idx_user_create` (`user_id`, `create_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='AI会话表';


-- -------------------------------------------------------------------------------------
--  t_ai_chat_message —— AI 问答消息
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ai_chat_message`;
CREATE TABLE `t_ai_chat_message`
(
    `id`              BIGINT      NOT NULL COMMENT '主键ID',
    `chat_session_id` BIGINT      NOT NULL COMMENT '所属会话ID',
    `role`            TINYINT     NOT NULL COMMENT '角色：1用户 2AI 3系统',
    `content`         TEXT        NOT NULL COMMENT '消息内容',
    `ref_chunks`      JSON                 DEFAULT NULL COMMENT '引用的知识块ID列表（可溯源）',
    `token_usage`     INT         NOT NULL DEFAULT 0 COMMENT '消耗token数',
    `latency_ms`      INT         NOT NULL DEFAULT 0 COMMENT '响应耗时（毫秒）',
    `confidence`      DECIMAL(4, 3)        DEFAULT NULL COMMENT '检索置信度（0~1，用于质量分析）',
    `feedback`        TINYINT              DEFAULT NULL COMMENT '反馈：1有用 0无用 NULL未评价',
    `create_time`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`         TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`         INT         NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    KEY `idx_chat_session_create` (`chat_session_id`, `create_time`),
    -- 【运营分析】捞点踩的问题去补知识库
    KEY `idx_feedback_create` (`feedback`, `create_time`),
    KEY `idx_create_time` (`create_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='AI问答消息表';


-- -------------------------------------------------------------------------------------
--  t_ai_ticket —— 转人工工单
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_ai_ticket`;
CREATE TABLE `t_ai_ticket`
(
    `id`               BIGINT       NOT NULL COMMENT '主键ID',
    `user_id`          BIGINT                DEFAULT NULL COMMENT '用户ID',
    `chat_session_id`  BIGINT                DEFAULT NULL COMMENT '来源会话ID',
    `question`         TEXT         NOT NULL COMMENT '用户问题',
    `answer_snapshot`  TEXT                  DEFAULT NULL COMMENT 'AI当时的回答（判断是知识缺失还是模型问题）',
    `status`           TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：1待处理 2处理中 3已解决 4已关闭',
    `handler_id`       BIGINT                DEFAULT NULL COMMENT '处理人（运营账号ID）',
    `resolve_note`     VARCHAR(500)          DEFAULT NULL COMMENT '处理结论（若因知识缺失则补文档）',
    `create_time`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`          TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`          INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 客服工作台按待处理排序
    KEY `idx_status_create` (`status`, `create_time`),
    KEY `idx_user_id` (`user_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='AI转人工工单表';


-- =====================================================================================
--  五、统计与风控
-- =====================================================================================

-- -------------------------------------------------------------------------------------
--  t_daily_stat —— 预聚合统计（看板用）
-- -------------------------------------------------------------------------------------
--  ⚠️ 为什么要预聚合：
--     看板要「近 30 天趋势」，直接 GROUP BY DATE(create_time) 扫百万行订单表，
--     每次查询 1-2 秒且拖垮 DB。预聚合表按天粒度只有几十行，毫秒返回。
--  ⚠️ 实时指标（当前库存、在线人数）走 Redis 计数器，不走本表
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_daily_stat`;
CREATE TABLE `t_daily_stat`
(
    `id`                BIGINT         NOT NULL COMMENT '主键ID',
    `stat_date`         DATE           NOT NULL COMMENT '统计日期',
    `session_id`        BIGINT         NOT NULL DEFAULT 0 COMMENT '场次ID（0 表示全局汇总）',
    `pv`                INT            NOT NULL DEFAULT 0 COMMENT '曝光量',
    `uv`                INT            NOT NULL DEFAULT 0 COMMENT '独立访客数',
    `order_cnt`         INT            NOT NULL DEFAULT 0 COMMENT '下单量',
    `paid_cnt`          INT            NOT NULL DEFAULT 0 COMMENT '支付量',
    `paid_amount_cent`  BIGINT         NOT NULL DEFAULT 0 COMMENT '支付金额（分）',
    `cancel_cnt`        INT            NOT NULL DEFAULT 0 COMMENT '取消量',
    `refund_cnt`        INT            NOT NULL DEFAULT 0 COMMENT '退款量',
    `waitlist_cnt`      INT            NOT NULL DEFAULT 0 COMMENT '候补量',
    `ai_qa_cnt`         INT            NOT NULL DEFAULT 0 COMMENT 'AI问答量',
    `ai_resolve_rate`   DECIMAL(5, 4)  NOT NULL DEFAULT 0 COMMENT 'AI自助解决率（0~1）',
    `create_time`       DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`       DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`           TINYINT        NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`           INT            NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    -- 唯一索引保证聚合任务幂等（重复执行同一天不会产生重复行，改用 ON DUPLICATE KEY UPDATE）
    UNIQUE KEY `uk_stat_date_session` (`stat_date`, `session_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='预聚合统计表';


-- -------------------------------------------------------------------------------------
--  t_user_violation —— 风控记录
-- -------------------------------------------------------------------------------------
DROP TABLE IF EXISTS `t_user_violation`;
CREATE TABLE `t_user_violation`
(
    `id`          BIGINT       NOT NULL COMMENT '主键ID',
    `user_id`     BIGINT       NOT NULL COMMENT '用户ID',
    `type`        TINYINT      NOT NULL COMMENT '违规类型：1高频请求 2多账号同IP 3设备异常 4黄牛特征',
    `reason`      VARCHAR(255)          DEFAULT NULL COMMENT '判定依据',
    `action`      TINYINT      NOT NULL DEFAULT 1 COMMENT '处置动作：1警告 2限流 3封禁',
    `expire_time` DATETIME              DEFAULT NULL COMMENT '处罚到期时间（到期自动解封）',
    `create_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`     TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    `version`     INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`),
    KEY `idx_user_create` (`user_id`, `create_time`),
    -- 【自动解封任务】扫 expire_time < now() 的记录
    KEY `idx_expire_time` (`expire_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='用户风控记录表';


SET FOREIGN_KEY_CHECKS = 1;


-- =====================================================================================
--  关于外键（重要设计决策）
-- =====================================================================================
--  本项目【不使用物理外键】，全部靠应用层保证引用完整性。
--
--  理由：
--    1. 性能：外键约束会在插入/更新时检查父表，产生额外的锁竞争。
--       高并发写入场景（如抢票）下这是可观的损耗。
--    2. 分库分表的阻碍：外键无法跨库，一旦分表就必须删除，届时改造成本高。
--    3. 运维困难：批量数据修复、数据归档、表结构变更都会被外键阻塞。
--    4. 已有替代方案：
--       · 逻辑删除保证数据不被误删
--       · 应用层在 Service 中校验关联关系（如下单时校验场次与票种匹配）
--       · 定时对账任务发现并修复孤儿数据
--
--  ⚠️ 代价：应用层必须更严谨。这也是为什么本项目的 Service 层
--     有大量「BizException.notNull(...)」式的关联校验。
--
--  这是《阿里巴巴Java开发手册》明确要求的做法：
--     「【强制】不得使用外键与级联，一切外键概念必须在应用层解决。」
-- =====================================================================================
