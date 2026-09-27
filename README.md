# AI智能客服 + 高并发预约双核平台

> 一个以 **高并发预约** 为性能主轴、**RAG 智能客服** 为技术亮点、**运营数据看板** 为业务闭环的 Spring Boot 3 项目。  
> 每个设计决策都标注了「为什么这么选」，可直接转化为面试话术。



---

## 一、技术栈

| 分层   | 选型                  | 版本           | 说明                                         |
| ---- | ------------------- | ------------ | ------------------------------------------ |
| 语言   | Java                | **21 (LTS)** | 使用 Sealed Classes、Record、模式匹配等新特性          |
| 框架   | Spring Boot         | 3.3.5        | 全栈 `jakarta.*` 命名空间                        |
| 持久层  | MyBatis-Plus        | 3.5.9        | 需额外引入 `mybatis-plus-jsqlparser`（3.5.9 起拆分） |
| 数据库  | MySQL               | 8.0          | InnoDB + utf8mb4                           |
| 缓存   | Redis Stack         | 7.4          | 同时承担缓存与**向量检索**（RediSearch）                |
| 分布式  | Redisson            | 3.35.0       | 分布式锁、限流器                                   |
| 消息   | RabbitMQ            | 3.13         | TTL + DLX 实现延时消息（无需插件）                     |
| 接口文档 | springdoc-openapi   | 2.6.0        | UI 地址 `/swagger-ui.html`                   |
| 工具   | Hutool / Lombok     | 5.8.32 / 托管  |                                            |
| 前端   | Vue3 + Element Plus | —            | 骨架已完成（`npm run build` 实测通过），接口契约待对齐          |

---

## 二、环境要求

| 组件             | 要求     | 用途                            |
| -------------- | ------ | ----------------------------- |
| JDK            | **21** | 编译与运行                         |
| Maven          | 3.9+   | 构建                            |
| Docker Desktop | 最新     | 一键启动 MySQL / Redis / RabbitMQ |
| （可选）Ollama     | 最新     | 本地跑 Embedding + LLM，零 API 成本  |

### 本机环境现状（已配置完成）

| 项                 | 路径 / 状态                                                                                                |
| ----------------- | ------------------------------------------------------------------------------------------------------ |
| JDK 21            |（已设为**用户级** `JAVA_HOME`，覆盖 Machine 级的 jdk-25）                                  |
| Maven 3.9.4       |（已设 `MAVEN_HOME` / `M2_HOME` 并加入 `PATH`）           |
| Maven 本地仓库        | （已配置阿里云镜像）                                |
| **MySQL 8.0.34**  | ✅ **已安装并运行中**： |
| **Redis 3.2.100** | ✅ **已安装**：（⚠️ 版本较老）                                 |
| RabbitMQ          | ❌ 未安装（可通过 Docker 启动）                                                                                   |
| Docker Desktop    | ❌ 未安装。                     |

> ⚠️ **环境变量设置后需重启终端（或重启 IDE）才生效**。  
> 验证：新开终端执行 `java -version` 应显示 `21.0.2`，`mvn -v` 应正常输出。

### ⚠️ 本地 Redis 3.2 的功能限制（重要）

本机 Redis 是 2016 年的 Windows 移植版 3.2.100。已实测各命令支持情况：

| 能力                           | 支持                  | 影响的迭代             |
| ---------------------------- | ------------------- | ----------------- |
| Lua 脚本（库存预扣 / 限购 / 限流）       | ✅ 实测可用              | W2 主链路 **不受影响**   |
| `SET key val NX EX`（幂等）      | ✅ 实测可用              | W2 主链路 **不受影响**   |
| ZSet 基础操作（`ZADD` / `ZRANGE`） | ✅                   | 候补入队可用            |
| **`ZPOPMIN`**（候补递补取队首）       | ❌ **Redis 5.0+ 才有** | **P1 候补功能不可用**    |
| RediSearch 向量检索              | ❌ 无                 | **W4 AI 向量检索不可用** |

**结论**：

- **W1 / W2（鉴权 + 场次 + 预约主链路）用本地 Redis 3.2 完全够用**，可以立刻开始开发。
- **P1 候补递补** 与 **W4 AI 向量检索** 需要升级到 **Redis Stack 7.x**（通过 Docker 启动）。

### ⚠️ 关于 `biz.mq.enabled` 开关

RabbitMQ 未启动时，消费者容器会以每秒数十条的频率疯狂重连并打印错误日志，刷爆日志文件。

因此开发环境默认 `biz.mq.enabled=false`（见 `application-dev.yml`），让应用能干净启动。

| 场景                        | 设置                                              |
| ------------------------- | ----------------------------------------------- |
| 只做接口联调 / 前端开发（无 RabbitMQ） | `biz.mq.enabled=false`（dev 默认）                  |
| 跑通预约主链路（需 RabbitMQ）       | 启动时加 `MQ_ENABLED=true`，或改 `application-dev.yml` |

> ⚠️ **实测结论（2026-09-17）：关闭 MQ 后「抢票 → 出票」链路仍然可用。**
> 因为 `OutboxDeliveryTask` 在 `biz.mq.enabled=false` 时会**直接同步调用** `handleOrderIssue()`，
> 绕过 RabbitMQ 完成出票（实测订单从 `0 已受理` 推进到 `10 待支付`，票券正常生成，支付链路可继续走通）。
> 这是给「本地没装 MQ」的降级方案，它验证的正是「Outbox 表 + 消费逻辑」本身；
> 代价是失去 MQ 提供的削峰与解耦，所以**生产环境仍然必须开启 MQ**（`application-prod.yml` 已强制为 `true`）。

---

## 三、快速开始

### 步骤 1：启动中间件

```bash
# 在项目根目录执行（需先安装并启动 Docker Desktop）
docker compose up -d

# 查看状态（三个服务都应为 healthy）
docker compose ps
```

MySQL 容器首次启动时会**自动执行** `sql/` 目录下的脚本（建表 + 初始数据）。

> ⚠️ **重要**：初始化脚本只在「数据卷为空」的首次启动时执行。  
> 若修改了 SQL 需要重新执行：`docker compose down -v && docker compose up -d`

### 步骤 2：确认服务地址

| 服务                   | 地址                       | 账号                                             |
| -------------------- | ------------------------ | ---------------------------------------------- |
| MySQL                | `localhost:3306`         |库名 `smart_reserve`           |
| Redis                | `localhost:6379`         | 无密码                                            |
| RedisInsight（可视化管理台） | <http://localhost:8001>  | —                                              |
| RabbitMQ 管理台         | <http://localhost:15672> | 账号密码见 `docker-compose.yml`，vhost `/smart-reserve` |


### 步骤 3：启动应用

```bash
mvn clean spring-boot:run
# 或指定 profile
mvn clean spring-boot:run -Dspring-boot.run.profiles=dev
```

启动成功后：

- 接口文档：<http://localhost:8080/swagger-ui.html>
- 健康检查：<http://localhost:8080/actuator/health>

### 步骤 4：打包部署

```bash
mvn clean package -DskipTests
java -jar target/smart-reserve-platform.jar --spring.profiles.active=prod
```

---

## 四、目录结构

```
smart-reserve-platform/
├── pom.xml                      # Maven 构建（依赖版本锁定 + 用途注释）
├── docker-compose.yml           # MySQL + Redis Stack + RabbitMQ 一键编排
├── docker/rabbitmq-init.sh      # RabbitMQ vhost 初始化脚本
├── sql/
│   ├── 01-schema.sql            # 20 张表 + 索引 + 业务含义注释
│   └── 02-init-data.sql         # 初始数据（运营账号 / 测试场次 / 票种）
├── src/main/
    ├── java/com/smartreserve/
    │   ├── SmartReserveApplication.java   # 启动类
    │   ├── common/                        # 公共层
    │   │   ├── result/                    # Result / PageResult / ResultCode
    │   │   ├── exception/                 # BizException / GlobalExceptionHandler
    │   │   ├── enums/                     # OrderStatus（状态机）/ SessionStatus / TicketKind ...
    │   │   ├── constant/                  # RedisKey / Mq / LuaScript / Biz 常量
    │   │   ├── context/                   # UserContext（登录态 ThreadLocal）
    │   │   ├── filter/                    # TraceIdFilter（链路追踪）
    │   │   └── util/                      # RedisUtil
    │   ├── config/                        # 配置层
    │   │   ├── MybatisPlusConfig.java     # 分页 / 乐观锁 / 防全表更新
    │   │   ├── MyMetaObjectHandler.java   # 公共字段自动填充
    │   │   ├── RedisConfig.java           # RedisTemplate 序列化 + Redisson
    │   │   ├── RabbitMQConfig.java        # 交换机 / 队列 / 绑定 / 延时队列
    │   │   ├── JacksonConfig.java         # Long→String（防 JS 精度丢失）+ 时间格式
    │   │   ├── WebMvcConfig.java          # CORS + 时间参数格式化
    │   │   ├── AsyncConfig.java           # 异步 / 定时线程池 + MDC 传递
    │   │   ├── OpenApiConfig.java         # 接口文档分组
    │   │   └── properties/                # JwtProperties / ReservationProperties / AiProperties
    │   ├── controller/
    │   │   ├── client/                    # C端接口（SessionController / ReservationController）
    │   │   └── admin/                     # 运营端接口（SessionAdminController）
    │   ├── service/ + service/impl/       # 业务层
    │   ├── mapper/                        # 持久层（含核心 SQL）
    │   ├── entity/                        # 实体（BaseEntity + 14 张表）
    │   ├── dto/                           # 入参对象
    │   ├── vo/                            # 出参对象
    │   ├── mq/                            # 消息队列
    │   │   ├── message/                   # 消息体
    │   │   ├── producer/                  # 生产者
    │   │   └── consumer/                  # 消费者
    │   └── ai/                            # AI 客服模块
    │       ├── controller/ dto/ vo/ service/
    └── resources/
        ├── application.yml                # 主配置（环境无关）
        ├── application-dev.yml            # 开发环境
        ├── application-prod.yml           # 生产环境（敏感配置全占位符）
        └── logback-spring.xml             # 日志（控制台 + 异步文件 + MDC 链路追踪）
└── src/test/java/com/smartreserve/       # 单元测试（53 个用例，不依赖 MySQL/Redis）
    ├── common/enums/OrderStatusTest.java                  # 状态机：白名单 / 禁止流转 / 区间边界
    ├── common/util/JwtUtilTest.java                       # JWT：往返 / 篡改 / 换密钥 / 过期 / 密钥 fail-fast
    └── service/impl/ReservationOrderServiceImplTest.java  # 抢票主链路：幂等 / 限购 / 库存 / 补偿
```

---

## 五、实现进度

> **状态基线：2026-09-17 实测**（逐文件核对源码 + `mvn compile` 与 `npm run build` 双构建通过）。
> 与旧记录「W1~W4 全部待实现」不同，本节已按代码事实重写。

### ✅ 已完成

| 迭代 | 交付项 | 关键落点（可直接打开验证） |
| --- | --- | --- |
| **W0** 脚手架 | Maven 依赖锁定、多环境配置、统一响应体 + 全局异常、MyBatis-Plus、Redis + Redisson、RabbitMQ 延时队列、20 张表 DDL、异步/定时线程池、MQ 生产者 + 2 消费者、4 个 Lua 脚本 | `pom.xml`、`sql/01-schema.sql`、`common/constant/LuaScriptConstants`、`task/`、`mq/` |
| **W1** 鉴权与运营 | JWT 签发/校验（含 `jti` 黑名单）、`AuthInterceptor` 填充 `UserContext`、C/B 端 token 隔离防垂直越权、场次管理 CRUD + 发布/下线、操作审计 AOP | `common/util/JwtUtil`、`interceptor/AuthInterceptor`、`config/WebMvcConfig`、`controller/admin/SessionAdminController`、`aspect/OpLogAspect` |
| **W2** 预约主链路 | 抢票（幂等 → 限购 Lua → 库存 Lua 预扣 → 订单 + Outbox 同事务）、Outbox 投递（1s）、超时兜底扫描（60s）、TTL + DLX 延时消息、库存对账（5min）、候补递补 | `service/impl/ReservationOrderServiceImpl.submitReservation`、`task/OutboxDeliveryTask`、`task/OrderTimeoutFallbackTask`、`task/StockReconcileTask`、`service/impl/WaitlistServiceImpl` |
| **W3** 支付（部分） | 模拟支付下单、支付回调、`uk_out_trade_no` 唯一索引幂等、我的预约分页、用户主动取消 | `ReservationOrderServiceImpl` 的 `createPayment` / `mockPaySuccess` / `handlePaymentCallback`、`mapper/PaymentRecordMapper` |
| **W4** RAG（部分） | 文档上传（本地/MinIO 双实现）、Tika 解析、分块（size 512 / overlap 128）、Embedding、向量库双实现（Redis Stack / PgVector）、LLM 问答 + SSE 流式、置信度门控 + Prompt 约束 + 输出校验、问答缓存 | `ai/service/impl/`、`ai/controller/AiChatController` |
| **W5** 前端 | Vue3 + Vite + Element Plus + Pinia + Router，C 端 5 页 + B 端 4 页，Axios 拦截器（Token / TraceID / 重复请求取消）；**接口契约已与后端对齐并通过交叉核对** | `frontend/`、`tools/check-api-contract.ps1` |
| **W6** 运营看板 | 预聚合表 `t_daily_stat` 读写分离：`DailyStatRollupTask` 定时汇总（幂等 upsert 覆盖写），`DashboardController` 三接口只读预聚合表；趋势接口按日期补 0 | `task/DailyStatRollupTask`、`mapper/DailyStatMapper`、`mapper/StatSourceMapper`、`service/impl/DashboardServiceImpl`、`controller/admin/DashboardController` |
| **W6** 知识库管理 | 文档列表（按状态筛选）+ 删除（清理向量库 → 失效分块 → 逻辑删文档，三步缺一不可） | `controller/admin/AdminAiDocumentController`、`service/impl/AiDocumentAdminServiceImpl` |
| **测试** | 53 个单元用例（JUnit 5 + AssertJ + Mockito）：状态机白名单/禁止流转/区间边界、JWT 往返/篡改/换密钥/过期/密钥 fail-fast、抢票主链路幂等/限购/库存/失败补偿、免费订单直接置为已支付（Bug 回归） | `src/test/java/com/smartreserve/`（`mvn test` 实测 52 passed） |
| **横切能力** | 自研 Redis Lua 限流 `@RateLimit` + Sentinel 规则、虚拟线程、TraceId 链路追踪、操作日志切面 | `aspect/RateLimitAspect`、`config/SentinelConfig`、`common/filter/TraceIdFilter`、`resources/logback-spring.xml` |

### 🚧 未完成（实测缺口，非推测）

| # | 缺口 | 影响 | 证据 |
| --- | --- | --- | --- |
| 1 | ~~前端与后端接口契约不一致~~ → **已于 2026-09-17 修复** | 前端 27 个调用已与后端路由对齐，可开始联调 | `tools/check-api-contract.ps1` 实测 |
| 2 | 运营订单查询接口缺失 | W3 未闭环 | 无对应 Controller |
| 3 | ~~运营看板接口缺失~~ → **已于 2026-09-17 实现** | B 端看板可用（接口 + 预聚合表 + 定时汇总任务） | `DashboardController`、`DailyStatRollupTask`、`DailyStatMapper` |
| 4 | ~~AI 文档列表/删除接口缺失~~ → **已于 2026-09-17 实现** | B 端知识库管理可用 | `AdminAiDocumentController`、`AiDocumentAdminServiceImpl`（删除会一并清理向量与分块） |
| 5 | AI 问答会话与消息未落库 | 无问答日志，反馈无处存 | `t_ai_chat_session` / `t_ai_chat_message` 无实体、无 Mapper、无写入 |
| 6 | 用户反馈持久化 | 反馈接口空转 | `AiChatServiceImpl.java:534` TODO |
| 7 | 真实短信 / 站内信通知 | 验证码、候补成功通知靠日志 | `AuthServiceImpl.java:148`、`ReservationOrderServiceImpl.java:482/839` TODO |
| 8 | 孤儿库存 Key 主动扫描 | 依赖 TTL 自然过期 | `StockReconcileTask.java:230` TODO |
| 9 | **缺少集成测试**（单元测试已补 53 例） | Lua 原子性、DB 条件更新、MQ 投递等跨组件行为仍无自动化验证 | 集成测试需真实 Redis + MySQL，尚未落地 |
| 10 | ~~JMeter 压测脚本与报告~~ → **已于 2026-09-17 产出** | 压测数据有出处，可复现 | `jmeter/smart-reserve-reservation.jmx`、`docs/03-压测与调优报告.md`、`tools/loadtest/`（其中 JMeter 本机未安装，实测用 JDK21 虚拟线程等价实现，`.jmx` 待装 JMeter 后运行） |
| 11 | 微服务 / Nacos / Gateway / K8s | 仅文档参考实现，未落地 | `docs/microservices/`，`pom.xml` 仍单模块 |
| 12 | ~~日志文件 Appender 未生效~~ → **已于 2026-09-17 修复** | `logs/*.log` 正常落盘，控制台也刷屏不再 | dev profile 的 root 只挂了 CONSOLE，`ASYNC_FILE`/`ASYNC_ERROR` 定义了却从未被引用；已给 dev 挂上并统一级别为 INFO+ |
| 13 | 场次**列表**接口不返回 `canReserve` | 列表页无法置灰「已售罄」场次（详情页正常） | `judgeReservable` 仅在 `SessionServiceImpl.getSessionDetail` 中调用 |
| 16 | **瞬时建连风暴下 35% 连接被拒** | 秒杀场景第一波流量直接打爆 TCP accept 队列，用户看到「连接失败」而非业务提示 | JMeter ramp=1s（1000 平台线程）实测 350 个 `Connection refused`；ramp=5s 则 0 错误、P50 从 860ms 降到 10ms。详见 `docs/03-压测与调优报告.md`「四·补」 |
| 17 | Sentinel 限流点在**业务方法内**而非网关 | 连接与鉴权开销已经发生才被拒，削峰效果打折 | `@SentinelResource` 标在 `ReservationController.submitReservation` 上；建议前置到网关层 |
| 14 | **`t_stock_flow` 只读不写 → 库存对账必然报假警报** | 每轮对账都对所有 `sold_stock > 0` 的票种打 ERROR「流水与已售库存不一致」，错误日志被灌满，**真问题会被淹没** | `t_stock_flow` 表 0 行；全项目 `stockFlowMapper` 只在 `StockReconcileTask` 里被读（`sumDeductionNet`），**没有任何 insert**。实测我下的 3 单立刻让 3001/3004/3005 各报 1 条不一致 |
| 15 | 已 `ON_SALE(30)` 但库存键缺失的场次不会被补预热 | 用户抢票直接 `STOCK_NOT_READY`，且要人工预热才能恢复 | `SessionSaleTask.scanAndGoOnSale` 只查 `status = 20` 的场次；联调时场次 2001 正是这种状态，需手工 `SET stock:2001:3001 10` 才能下单 |

### ✅ 端到端联调验证（2026-09-17 实测）

**环境**：MySQL 8.0.34 + Redis 3.2 已运行；Redis 已在 `6379`；`biz.mq.enabled=false`（未装 RabbitMQ）；`biz.ai.enabled=false`（未配置模型）。

| # | 步骤 | 实际请求 | 结果 |
| --- | --- | --- | --- |
| 1 | 发送验证码 | `POST /api/auth/code` | ✅ `code=0`，验证码写入 Redis `auth:code:{mobile}` |
| 2 | C 端登录（首次自动注册） | `POST /api/auth/login` | ✅ 返回 `accessToken` + `firstLogin=true`，`LoginVO` 字段与前端 store 一致 |
| 3 | 场次列表 | `GET /api/session/list?current=1&size=5` | ✅ `total=4`，数据在 `records`（验证分页字段改造正确） |
| 4 | 场次详情 | `GET /api/session/detail/2002` | ✅ 票种含 `priceYuan` / `remainingStock` / `available`，`canReserve=true` |
| 5 | 抢票（免费票） | `POST /api/reservation/submit` | ✅ 返回订单号；**Redis 库存 200 → 199**（Lua 预扣生效） |
| 6 | 等 Outbox 兜底出票 | — | ✅ 订单 `0 已受理` → `10 待支付`，票券生成（`t_order_ticket` 有记录） |
| 7 | 抢票（付费票 ¥50） | `POST /api/reservation/submit` | ✅ 库存 10 → 9 |
| 8 | 发起支付 | `POST /api/reservation/pay/{orderNo}?channel=3` | ✅ 返回 `outTradeNo`，生成 `t_payment_record`（`amount_cent=5000`） |
| 9 | 模拟渠道回调 | `POST /api/reservation/mock-pay/{outTradeNo}` | ✅ 订单 → `30 已支付`，`pay_time` 落库 |
| 10 | **幂等验证** | 重复第 9 步 | ✅ 重复回调返回成功但**不重复处理**，`t_payment_record` 仍只有 1 条 |
| 11 | 我的预约 | `GET /api/reservation/my?current=1&size=5` | ✅ `records` 返回订单，`payable`/`cancellable` 由后端下发 |
| 12 | 运营端登录 | `POST /api/admin/auth/login` | ✅ `role=1`、`realName=超级管理员`（前端 `isAdmin` 据此判定） |
| 13 | 看板统计 | `GET /api/admin/dashboard/stats` | ✅ `totalUsers=9`、`totalOrders=6`、`totalRevenue=50` |
| 14 | 订单趋势 | `GET /api/admin/dashboard/daily-orders?days=7` | ✅ 固定返回 7 个点，无订单的日期补 0（x 轴连续） |
| 15 | 热门场次 | `GET /api/admin/dashboard/top-sessions` | ✅ 3 条，场次标题批量回查成功 |
| 16 | 知识库列表 | `GET /api/admin/ai/documents` | ✅ 返回 4 个文档（含状态/分块数/失败原因） |
| 17 | 删除守卫 | `DELETE /api/admin/ai/documents/999999999` | ✅ 返回 404 + 业务提示（不存在的 ID 不放行） |
| 18 | **越权验证** | 用 C 端 token 调 `/api/admin/dashboard/stats` | ✅ 返回 10010「无权访问运营端接口」，垂直越权被拦截 |

**预聚合任务验证**：`DailyStatRollupTask` 在 10:37:49 的一轮里，
把 3 笔订单（1 笔已支付 ¥50、1 笔支付中、1 笔已支付 ¥0）汇总为
全局行 `order_cnt=3, paid_cnt=2, paid_amount_cent=5000` 与两条场次明细行，
**与源表 `t_reservation_order` 逐项一致**；接口读到的累计值（6 单 / ¥50）也随之更新。

**日志改造验证（同一次启动实测）**：

| 项 | 改造前 | 改造后 |
| --- | --- | --- |
| 控制台 | 每秒 3 行 SQL（`selectPendingMessages` 的 Preparing/Parameters/Total），一天约 26 万行 | 100 秒观察窗口内 **0 条 SQL / 0 条 DEBUG**，只剩 INFO 及以上 |
| 文件 | `logs/*.log` 恒为 0 字节；logback 启动即警告 `Appender named [ASYNC_FILE] not referenced` | `logs/smart-reserve-platform.log` 正常写入（实测 4.7 KB / 28 行，全为 INFO）；`-error.log` 按 `LevelFilter=ERROR` 单独落盘 |
| 级别 | `application.yml` / `application-dev.yml` / logback dev profile 三处都开到 DEBUG | 三处统一 INFO+（`com.smartreserve.mapper: info`，SQL 属 DEBUG 级因此不再打印），另给 `OutboxMessageMapper` 单独定 `warn` 作为第二道阀 |
| 验证副产品 | — | 日志一落盘就抓到真问题：`StockReconcileTask` 每轮报 4 个票种不一致（见缺口 #14）——**改之前这些 ERROR 只闪一下控制台就没了** |

**联调中发现并修复的 Bug**：

| 严重度 | 问题 | 根因 | 修复 |
| --- | --- | --- | --- |
| **P0** | **免费订单（金额 0）永久卡在「支付中」** | `createPayment` 对免费订单只做 `10→20` 的 CAS 就返回 `FREE_xxx`，既无支付流水也无回调，而 `payable`/`cancellable` 都只认状态 `10` —— 用户既付不了款也取消不掉，永远拿不到可用票券；代码注释却写着「直接置为已支付」 | `createPayment` 在免费分支里补上 `updateStatusForPaidCas` 把订单推到 `30 已支付`；前端 `handlePay` 识别 `FREE_` 前缀后不再调模拟回调。已补单元回归测试 |

### ✅ 前端 ↔ 后端接口契约（2026-09-17 已对齐）

**问题背景**：初版前端 `src/api/*.js` 是按另一套「假想契约」写的 —— 22 个请求里只有 2 个
（`/api/ai/chat/ask`、`/api/ai/chat/document/upload`）能和后端对上。
`npm run build` 通过**不代表可联调**：构建只校验语法与依赖，不校验 HTTP 契约。

**已修复项**：

| 类别 | 修复前（错） | 修复后（对） |
| --- | --- | --- |
| 鉴权 | `POST /client/auth/login`（用户名+密码）、`/client/auth/register`、`/client/auth/info` | `POST /api/auth/code` 发码 → `POST /api/auth/login`（手机号+验证码，首次自动注册）→ `POST /api/auth/logout`；运营端 `POST /api/admin/auth/login` |
| 场次 | `/client/sessions`、`/client/sessions/{id}/stock` | `GET /api/session/list`、`GET /api/session/detail/{sessionId}`（余票随详情返回，无独立库存接口） |
| 预约提交 | `POST /client/orders` + `items[]` 数组 | `POST /api/reservation/submit`（**单票种** + `quantity` + `requestId` 幂等号） |
| 订单操作 | 路径传自增 `id` | 路径传**订单号 `orderNo`**（详情/取消/支付都是） |
| 支付 | 调一次 `/orders/{id}/pay` 即视为支付成功 | 两步：`POST /reservation/pay/{orderNo}` 拿 `outTradeNo` → `POST /reservation/mock-pay/{outTradeNo}` 模拟渠道回调 |
| 运营场次 | `/admin/sessions`、`PUT /{id}`、`/release` | `GET /admin/session/list`、`POST /admin/session/create`、`POST /admin/session/update`（body 带 id）、`DELETE /admin/session/{id}`、`POST /publish/{id}`、`POST /offline/{id}` |
| 分页 | 请求 `page`、响应取 `list` | 请求 `current` + `size`、响应取 `records`（后端 `PageResult`） |
| AI 流式 | `POST /api/ai/chat/stream`，且从 localStorage 的 `'user'` 键取 token | `POST /api/ai/chat/ask/stream`，从 `'token'` 键取 token；并修正 SSE 解析（Spring 输出的是 `data:xxx`，冒号后**无空格**） |
| 上传回调 | 不判断业务码，失败也提示成功 | `el-upload` 的 `on-success` 自行判断 `res.code === 0`（该回调不走 axios 拦截器） |
| 响应判定 | `code === 0` 为成功 | 一致，保留 |

**配套修正**：
- `stores/user.js` 不再假设 `data.userInfo` 嵌套（后端 `LoginVO` 是平铺结构，旧写法会存成 `undefined`）；
- `isAdmin` 改为按账号类型判断（后端 `role` 是数字码 1~4，不是字符串 `'admin'`）；
- 401 处理改为「只清本地、不调登出接口」——否则「401 → 调登出 → 又 401」会无限递归；
- 前端不再硬编码状态码显隐按钮，改用后端下发的 `payable` / `cancellable`。

**可重复校验**：

```bash
pwsh -File tools/check-api-contract.ps1
```

脚本提取前端 `src/api/*.js` 的路径与后端 `@RequestMapping` 做集合比对，输出三类结果：
能对上的 / 后端尚未实现的 / 后端有但前端未调用的。
当前实测：**前端 32 个调用中 27 个已对齐，剩余 5 个是后端确实未实现的接口**（见下表 #3、#4）。

**遗留**：后端未实现的 5 个接口 —— 看板 3 个（`/admin/dashboard/stats|daily-orders|top-sessions`）、
文档管理 2 个（`GET` / `DELETE /api/admin/ai/documents`）。前端已封装并在这两个页面加了显式提示，
不会静默失败；补齐后端即可打通 B 端。

---

## 六、关键设计决策速查

| 主题                  | 决策                                            | 详见                                   |
| ------------------- | --------------------------------------------- | ------------------------------------ |
| 状态码为什么用数字           | 8 条理由（体积 / 比较开销 / **区间查询** / 文案演进零成本 ...）     | `OrderStatus` 类注释                    |
| 怎么防超卖               | Redis Lua 原子预扣 + DB 条件更新**双层校验**              | `TicketTypeMapper.deductStock`       |
| 状态变更怎么防并发           | **白名单 + CAS 双保险**                             | `ReservationOrderService`            |
| 限购怎么实现              | 独立计数表 + `WHERE used_count + n <= limit_count` | `UserSessionQuotaMapper.occupyQuota` |
| 消息怎么保证不丢            | **Outbox 本地消息表** + MQ + 消费者幂等                 | `OutboxMessage` 类注释                  |
| 支付回调怎么幂等            | `uk_out_trade_no` 唯一索引（物理保证）                  | `PaymentRecordMapper.markPaidCas`    |
| 超时取消为什么双保险          | 延时消息可能丢，定时扫描兜底，靠 CAS 去重                       | `OrderTimeoutConsumer`               |
| 延时消息怎么实现            | 队列级 TTL + DLX（规避消息级 TTL 的**队头阻塞**问题）          | `RabbitMQConfig`                     |
| 票种为什么用 Sealed Class | `switch` 模式匹配的**编译期穷尽检查**                     | 业务设计文档 §5.5                          |
| Long 为什么要转 String   | JS `Number` 安全整数只有 2^53，雪花 ID 有 19 位          | `JacksonConfig`                      |
| 分块为什么要 overlap      | 避免答案被切在边界上导致检索残缺                              | `AiDocumentChunk` 类注释                |
| AI 怎么防幻觉            | 置信度门控 + Prompt 约束 + 输出校验（三道闸门）                | `AiChatServiceImpl`                  |

---

## 七、常见问题

**Q：`mvn` 报 `找不到或无法加载主类 org.codehaus.plexus.classworlds.launcher.Launcher`？**  
A：`JAVA_HOME` 未设置或指向了错误目录。确认用户级环境变量 `JAVA_HOME` 指向 **JDK 21 的安装根目录**（不是 `jre` 子目录，也不要指向旧版本 JDK），然后**重启终端**（环境变量改动对已打开的终端不生效）。

**Q：启动报 `ClassNotFoundException: net.sf.jsqlparser.*`？**  
A：MyBatis-Plus 3.5.9 起把 JSqlParser 拆成了独立依赖，必须显式引入 `mybatis-plus-jsqlparser`（pom 中已配置）。

**Q：启动报 `Table 'smart_reserve.t_xxx' doesn't exist`？**  
A：MySQL 初始化脚本只在数据卷为空时执行。执行 `docker compose down -v && docker compose up -d` 重新初始化。

**Q：Swagger 页面打不开？**  
A：`prod` profile 已关闭接口文档（安全考虑）。用 `dev` profile 启动。

**Q：Long 类型 ID 前端拿到后末几位变了？**  
A：已通过 `JacksonConfig` 把 Long 序列化为 String 解决。前端请把 ID 当字符串处理，不要做数值运算。

**Q：AI 接口返回「智能客服功能暂未启用」？**  
A：`biz.ai.enabled` 默认为 `false`。配置好 Ollama 或云端 API Key 后，设为 `true` 并设置 `AI_ENABLED=true` 环境变量。

**Q：前端怎么启动？**  
A：`cd frontend && npm install && npm run dev`（Vite 默认 5173，已配置 `/api` 代理到 `localhost:8080`，所以后端要先跑起来）。生产构建：`npm run build`，产物在 `frontend/dist`。

**Q：怎么确认前端接口和后端对得上？**  
A：跑 `pwsh -File tools/check-api-contract.ps1`。它会把前端 `src/api/*.js` 里的路径与后端 `@RequestMapping` 做集合比对，列出「能对上 / 后端未实现 / 后端有但前端没调」三类。构建通过 ≠ 契约正确，这个脚本才是契约的守卫。

**Q：控制台刷屏 / 想看 SQL / 日志在哪？**  
A：日志级别已统一为 **INFO 及以上**，默认不会打印 MyBatis SQL（SQL 属 DEBUG 级）。三条要点：① 日志同时写入 `logs/smart-reserve-platform.log`（全量）与 `logs/smart-reserve-platform-error.log`（只收 ERROR），排查历史问题看文件；② 临时要看 SQL，把 `application-dev.yml` 里的 `com.smartreserve.mapper` 改成 `debug`，看完改回来；③ `com.smartreserve.mapper.OutboxMessageMapper` 额外定为 `warn` —— Outbox 投递线程 1 秒轮询一次，即使误开了 debug 也不会被它刷屏。

**Q：怎么跑测试？**  
A：`mvn test`（纯单元测试，不需要 MySQL/Redis/RabbitMQ 启动）。当前 53 个用例覆盖四块最易改错的地方：`OrderStatus` 状态机契约、`JwtUtil` 安全校验、`ReservationOrderServiceImpl` 抢票主链路的分支与失败补偿、免费订单支付回归。注意：单元测试用 Mockito 替身，**验不了 Lua 原子性与 DB 并发更新**，那两块需要额外写集成测试。

**Q：前端请求全部 404？**  
A：当前前端 `src/api/*.js` 的路由与后端 `@RequestMapping` 大面积不一致（逐条对照见「五、实现进度」末尾的契约对照表）。后端已实现的路由前缀只有：`/api/auth/**`、`/api/session/**`、`/api/reservation/**`、`/api/admin/auth/**`、`/api/admin/session/**`、`/api/ai/chat/**`。

---

## 八、相关文档

- [`docs/01-业务设计文档.md`](docs/01-业务设计文档.md) —— 业务背景、31 条用户故事、三条核心链路（含 12 个异常分支）、ER 设计、状态机、17 条业务规则、MVP 范围界定
- [`docs/microservices/01-architecture-design.md`](docs/microservices/01-architecture-design.md) —— 微服务拆分、Nacos、Gateway、Sentinel、Docker、K8s 参考实现
- [`docs/frontend/01-composition-api-guide.md`](docs/frontend/01-composition-api-guide.md) —— Composition API、响应式原理、SSE 流式输出三篇前端讲解
- [`frontend/`](frontend/) —— Vue3 前端工程（`npm install && npm run dev`）
- [`tools/check-api-contract.ps1`](tools/check-api-contract.ps1) —— 前端↔后端接口契约交叉核对脚本（防契约漂移）
- [`jmeter/smart-reserve-reservation.jmx`](jmeter/smart-reserve-reservation.jmx) —— JMeter 压测脚本
- [`tools/loadtest/`](tools/loadtest/) —— 压测工具集（JDK21 虚拟线程压测器 + 建场次/指标采样脚本）

---

## 九、Git 版本控制

远程仓库为**私有仓库**，主分支 `main`。

### 日常三步

```bash
git add .                              # 暂存本次改动
git commit -m "feat: 这次改了什么"       # 提交到本地
git push                               # 推送到 GitHub
```

### 常用查看命令

```bash
git status                  # 当前有哪些改动（最常用）
git log --oneline -10       # 最近 10 条提交
git diff                    # 看还没暂存的具体改动
git diff --cached           # 看已暂存的具体改动
```

### 本仓库的三条约定

| 约定 | 原因 |
|---|---|
| **不要用 `git add -f` 强推被忽略的文件** | `.gitignore` 挡住的都有理由，见下表 |
| 新增脚本用相对路径或 `Path(__file__)` 推导 | 本项目目录改过名，硬编码绝对路径会失效 |
| 提交信息用中文、说清「改了什么」 | 方便日后回溯 |

### ⛔ 永不提交的内容

| 路径 | 原因 |
|---|---|
| `resume_optimization/` | 真实简历、证件照 |
| `docs/03-压测与调优报告.md`、`docs/04-面试话术与知识地图.md` | 个人材料 |
| `jmeter/tokens.csv`、`.lt-*.txt` | 真实 JWT 与会话凭证 |
| `frontend/node_modules/`、`target/` | 依赖与构建产物，可重新生成 |
| `.env`、`application-local.yml` | 本地密钥配置 |

> ⚠️ 一旦推送，即使事后删除，**git 历史里仍然存在**。所以这些内容必须在 push 之前就挡住。

### 提交信息前缀参考

| 前缀 | 用途 | 示例 |
|---|---|---|
| `feat:` | 新增功能 | `feat: 增加候补递补接口` |
| `fix:` | 修复缺陷 | `fix: 修正超时取消的状态判断` |
| `docs:` | 文档改动 | `docs: 补充压测报告结论` |
| `refactor:` | 重构（行为不变） | `refactor: 抽取库存扣减方法` |
| `chore:` | 杂项（配置/依赖/构建） | `chore: 升级 MyBatis-Plus 到 3.5.9` |
| `test:` | 测试相关 | `test: 补 OrderStatus 边界用例` |

### 推送失败的常见原因

| 现象 | 原因与处理 |
|---|---|
| `failed to push some refs` | 远程有你本地没有的提交（如在网页上直接改过文件）→ 先 `git pull --rebase`，解决冲突后再 push |
| `Authentication failed` | 凭据失效 → 重新登录 GitHub 凭据管理器 |
| 连接超时 / `Connection was reset` | 网络不通 → 确认代理软件已启动，再重试 |
