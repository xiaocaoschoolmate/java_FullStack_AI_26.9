-- =====================================================================================
--  AI智能客服 + 高并发预约双核平台 —— 初始数据脚本
-- =====================================================================================
--  执行方式：MySQL 容器首次启动时自动执行（docker-entrypoint-initdb.d）
--  手动执行：mysql -uroot -p smart_reserve < sql/02-init-data.sql
--
--  ⚠️ 本脚本是【幂等】的：使用 INSERT ... ON DUPLICATE KEY UPDATE 或先 DELETE 再 INSERT，
--     重复执行不会产生重复数据。这是初始化脚本的基本要求
--     （因为容器重启、手动补跑都可能触发重复执行）。
--
--  ⚠️ ID 说明：正常业务插入时主键由雪花算法生成（19 位），
--     但初始数据使用【小整数 ID】（1001、2001...），便于人工识别与调试。
--     这与雪花算法并不冲突 —— 雪花 ID 只是一个 Long，小整数同样是合法的 Long。
-- =====================================================================================

USE `smart_reserve`;

SET NAMES utf8mb4;

-- =====================================================================================
--  一、运营账号
-- =====================================================================================
--  ⚠️ 密码哈希由 tools/GeneratePasswordHash.java 生成（BCrypt strength=10）
--
--  账号密码对照：
--    admin    / admin123456   （超管，可做所有操作）
--    operator / admin123456   （运营，可管理场次）
--
--  ⚠️ 若需生成新密码哈希，执行：
--     mvn dependency:build-classpath -Dmdep.outputFile=target/cp.txt
--     javac -encoding UTF-8 -cp "target/classes;$(cat target/cp.txt)" -d target/tools tools/GeneratePasswordHash.java
--     java -cp "target/classes;target/tools;$(cat target/cp.txt)" GeneratePasswordHash 新密码
--
--  ⚠️ 安全提醒：生产环境必须删除或修改这两个账号的密码！
-- =====================================================================================
DELETE FROM `t_ops_user` WHERE `id` IN (1001, 1002);
INSERT INTO `t_ops_user` (`id`, `username`, `password_hash`, `real_name`, `role`, `status`,
                          `create_time`, `update_time`, `deleted`, `version`)
VALUES (1001, 'admin',
        '$2a$10$9kius6kp/vOQE89yrG9Y2.3jR9e4oEIpH1iozmhFbTfqmV4ercS6W',
        '超级管理员', 1, 1, NOW(), NOW(), 0, 0),
       (1002, 'operator',
        '$2a$10$9kius6kp/vOQE89yrG9Y2.3jR9e4oEIpH1iozmhFbTfqmV4ercS6W',
        '运营小李', 2, 1, NOW(), NOW(), 0, 0);


-- =====================================================================================
--  二、C端测试用户
-- =====================================================================================
--  ⚠️ 风控等级说明（用于测试限流/黑名单逻辑）：
--     10001  正常用户
--     10002  观察用户（risk_level=1）
--     10003  受限用户（risk_level=2，抢票会被拒绝）
-- =====================================================================================
DELETE FROM `t_user` WHERE `id` IN (10001, 10002, 10003);
INSERT INTO `t_user` (`id`, `mobile`, `nickname`, `status`, `risk_level`, `register_source`,
                      `create_time`, `update_time`, `deleted`, `version`)
VALUES (10001, '13800138001', '测试用户A', 1, 0, 1, NOW(), NOW(), 0, 0),
       (10002, '13800138002', '测试用户B', 1, 1, 1, NOW(), NOW(), 0, 0),
       (10003, '13800138003', '受限用户C', 1, 2, 1, NOW(), NOW(), 0, 0);


-- =====================================================================================
--  三、场次（覆盖三种典型状态，便于测试不同分支）
-- =====================================================================================
--  场次 2001：放票中（status=30）—— 用于测试抢票主链路
--  场次 2002：已发布待放票（status=20）—— 用于测试「放票时间未到」分支
--  场次 2003：已结束（status=50）—— 用于测试「场次已结束」分支
--
--  ⚠️ 时间说明：使用 DATE_ADD(NOW(), INTERVAL ...) 动态计算，
--     保证无论何时初始化，数据都是「当前有效」的。
--     若写死时间，过几天再初始化就会出现「场次已过期」的尴尬情况。
--
--  ⚠️ total_stock 必须等于该场次下所有票种 total_stock 之和（业务一致性）：
--     场次 2001：10(成人) + 200(儿童) + 50(VIP)     = 260
--     场次 2002：200(免费) + 50(凭证兑换)           = 250
--     场次 2003：1000(普通入园) + 100(已下架票种)   = 1100
--     ⚠️ 注意「已下架票种」是否计入需业务明确。本项目约定：total_stock 统计
--        「创建时配置的全部票种」，下架不影响总数（下架只是停止新预约）。
-- =====================================================================================
DELETE FROM `t_session` WHERE `id` IN (2001, 2002, 2003);
INSERT INTO `t_session` (`id`, `session_no`, `title`, `category`, `venue_name`, `address`,
                         `start_time`, `end_time`, `sale_start_time`, `sale_end_time`,
                         `total_stock`, `per_user_limit`, `status`, `rule_json`, `create_by`,
                         `create_time`, `update_time`, `deleted`, `version`)
VALUES
    -- 场次1：放票中（放票时间已过，场次尚未开始）—— 库存 10+200+50 = 260
    (2001, 'S20260916A001', '【测试】9月体检中心 A区 上午场', 1,
     '市第一体检中心', '幸福路 100 号 3 号楼',
     DATE_ADD(NOW(), INTERVAL 2 DAY), DATE_ADD(NOW(), INTERVAL 2 DAY) + INTERVAL 4 HOUR,
     DATE_SUB(NOW(), INTERVAL 1 HOUR), DATE_ADD(NOW(), INTERVAL 1 DAY),
     260, 2, 30,
     '{"needRealName":true,"arriveAheadMinutes":30,"refundDeadlineHours":24}',
     1001, NOW(), NOW(), 0, 0),

    -- 场次2：已发布，尚未到放票时间（放票时间在未来 1 小时）—— 库存 200+50 = 250
    (2002, 'S20260916A002', '【测试】9月疫苗接种 下午场', 2,
     '社区卫生服务中心', '和平路 88 号',
     DATE_ADD(NOW(), INTERVAL 3 DAY), DATE_ADD(NOW(), INTERVAL 3 DAY) + INTERVAL 3 HOUR,
     DATE_ADD(NOW(), INTERVAL 1 HOUR), DATE_ADD(NOW(), INTERVAL 2 DAY),
     250, 1, 20,
     '{"needRealName":true,"arriveAheadMinutes":15}',
     1001, NOW(), NOW(), 0, 0),

    -- 场次3：已结束（用于测试终态校验）—— 库存 1000+100 = 1100
    (2003, 'S20260901A003', '【测试】9月1日 景区分时段入园（已结束）', 3,
     '城市植物园', '绿荫大道 1 号',
     DATE_SUB(NOW(), INTERVAL 5 DAY), DATE_SUB(NOW(), INTERVAL 5 DAY) + INTERVAL 8 HOUR,
     DATE_SUB(NOW(), INTERVAL 10 DAY), DATE_SUB(NOW(), INTERVAL 6 DAY),
     1100, 4, 50,
     '{"needRealName":false}',
     1001, NOW(), NOW(), 0, 0);


-- =====================================================================================
--  四、票种（覆盖 5 种 ticket_kind，用于测试 Sealed Classes 的差异化逻辑）
-- =====================================================================================
--  ⚠️ spec_json 的结构必须与 Java 侧 TicketSpec 的多态反序列化配置一致：
--     {"kind":"REFUNDABLE","priceCent":5000,"refundDeadlineHours":24}
--     Jackson 通过 kind 字段决定反序列化成哪个 Record
--
--  ⚠️ 库存设计说明：
--     total_stock - sold_stock - locked_stock = 可用库存
--     这里故意让 3001 的库存较小（10 张），便于快速压测到「售罄」分支
-- =====================================================================================
DELETE FROM `t_ticket_type` WHERE `id` IN (3001, 3002, 3003, 3004, 3005, 3006, 3007);
INSERT INTO `t_ticket_type` (`id`, `session_id`, `name`, `code`, `price_cent`,
                             `total_stock`, `sold_stock`, `locked_stock`, `per_user_limit`,
                             `ticket_kind`, `spec_json`, `status`,
                             `create_time`, `update_time`, `deleted`, `version`)
VALUES
    -- 场次 2001 的票种
    (3001, 2001, '成人票', 'ADULT', 5000, 10, 0, 0, 2, 3,
     '{"kind":"REFUNDABLE","priceCent":5000,"refundDeadlineHours":24}', 1, NOW(), NOW(), 0, 0),
    (3002, 2001, '儿童票', 'CHILD', 2500, 200, 0, 0, 2, 2,
     '{"kind":"PAID","priceCent":2500}', 1, NOW(), NOW(), 0, 0),
    (3003, 2001, 'VIP 快速通道票', 'VIP', 20000, 50, 0, 0, 1, 4,
     '{"kind":"MEMBER_ONLY","priceCent":20000,"minMemberLevel":2}', 1, NOW(), NOW(), 0, 0),

    -- 场次 2002 的票种
    (3004, 2002, '免费接种票', 'FREE', 0, 200, 0, 0, 1, 1,
     '{"kind":"FREE","requireIdCardReason":"疫苗接种需实名登记"}', 1, NOW(), NOW(), 0, 0),
    (3005, 2002, '凭证兑换票', 'VOUCHER', 0, 50, 0, 0, 1, 5,
     '{"kind":"VOUCHER","requiredVoucherPrefix":"VC"}', 1, NOW(), NOW(), 0, 0),

    -- 场次 2003 的票种（已结束场次，票种仍保留）
    (3006, 2003, '普通入园票', 'NORMAL', 3000, 1000, 1000, 0, 4, 2,
     '{"kind":"PAID","priceCent":3000}', 1, NOW(), NOW(), 0, 0),
    (3007, 2003, '已下架票种示例', 'OFFLINE', 1000, 100, 0, 0, 2, 2,
     '{"kind":"PAID","priceCent":1000}', 0, NOW(), NOW(), 0, 0);


-- =====================================================================================
--  五、AI 知识库文档
-- =====================================================================================
--  ⚠️ 这里只插入文档元数据，chunk 数据需要走「上传 → 解析 → 向量化」链路生成。
--     若已配置 Ollama，可通过接口上传真实文档：
--       POST /api/ai/chat/document/upload
--
--  ⚠️ current_version 初始为 0（未生效），走完向量化后才切到 1。
--     这是「蓝绿发布」思想：新版本先构建，构建完成才切换生效版本。
-- =====================================================================================
DELETE FROM `t_ai_document` WHERE `id` IN (4001, 4002);
INSERT INTO `t_ai_document` (`id`, `title`, `file_name`, `file_type`,
                             `doc_version`, `current_version`, `chunk_count`, `status`,
                             `error_msg`, `upload_by`,
                             `create_time`, `update_time`, `deleted`, `version`)
VALUES (4001, '体检预约须知', '体检预约须知.md', 'md', 0, 0, 0, 0, NULL, 1001, NOW(), NOW(), 0, 0),
       (4002, '常见问题 FAQ', '常见问题FAQ.md', 'md', 0, 0, 0, 0, NULL, 1001, NOW(), NOW(), 0, 0);


-- =====================================================================================
--  六、统计表初始化（近 7 天的空数据行）
-- =====================================================================================
--  ⚠️ 为什么要预置空行：让看板的「近 7 天趋势」图表有完整的时间轴，
--     不会因为某天没有数据而出现断点。
--     聚合任务使用 ON DUPLICATE KEY UPDATE，会更新这些行而非插入新行。
--
--  ⚠️ 为什么要显式给 id：本表主键是 BIGINT NOT NULL 且【没有 AUTO_INCREMENT】
--     （全项目主键由雪花算法生成，不使用数据库自增）。
--     所以 INSERT ... SELECT 时必须自己算出 id，否则报
--     "Field 'id' doesn't have a default value"。
--     这里用 900000 + seq 作为预留的「种子数据 ID 段」，与业务数据（雪花ID）区分开。
-- -------------------------------------------------------------------------------------
INSERT INTO `t_daily_stat` (`id`, `stat_date`, `session_id`, `create_time`, `update_time`, `deleted`, `version`)
SELECT 900000 + seq, DATE_SUB(CURDATE(), INTERVAL seq DAY), 0, NOW(), NOW(), 0, 0
FROM (SELECT 0 AS seq
      UNION ALL SELECT 1
      UNION ALL SELECT 2
      UNION ALL SELECT 3
      UNION ALL SELECT 4
      UNION ALL SELECT 5
      UNION ALL SELECT 6) AS days
ON DUPLICATE KEY UPDATE `update_time` = NOW();


-- =====================================================================================
--  验证：查询初始化结果
-- =====================================================================================
SELECT '运营账号' AS `表`, COUNT(*) AS `记录数` FROM `t_ops_user`
UNION ALL
SELECT 'C端用户', COUNT(*) FROM `t_user`
UNION ALL
SELECT '场次', COUNT(*) FROM `t_session`
UNION ALL
SELECT '票种', COUNT(*) FROM `t_ticket_type`
UNION ALL
SELECT 'AI文档', COUNT(*) FROM `t_ai_document`
UNION ALL
SELECT '统计行', COUNT(*) FROM `t_daily_stat`;

-- 查看场次与票种的可售情况（验证 total - sold - locked 的计算）
SELECT s.`session_no`                                                                   AS `场次编号`,
       s.`title`                                                                        AS `场次标题`,
       s.`status`                                                                       AS `场次状态`,
       tt.`name`                                                                        AS `票种`,
       tt.`price_cent` / 100                                                             AS `单价元`,
       tt.`total_stock`                                                                 AS `总库存`,
       tt.`total_stock` - tt.`sold_stock` - tt.`locked_stock`                            AS `可用库存`,
       tt.`ticket_kind`                                                                 AS `票种类型`
FROM `t_session` s
         JOIN `t_ticket_type` tt ON tt.`session_id` = s.`id`
WHERE s.`deleted` = 0
  AND tt.`deleted` = 0
ORDER BY s.`id`, tt.`id`;
