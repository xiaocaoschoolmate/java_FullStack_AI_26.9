# AI智能客服 + 高并发预约双核平台

> 一个以 **高并发预约** 为性能主轴、**RAG 智能客服** 为技术亮点、**运营数据看板** 为业务闭环的 Spring Boot 3 项目。  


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
| 2 | ~~运营订单查询接口缺失~~ → **已于 2026-10-06 实现** | 修复前：运营端只有场次管理 / 看板 / 知识库，**看不到用户下的单**，W3 闭环缺一块。修复后：运营可跨用户查订单 | 新增 `controller/admin/OrderAdminController`（`/api/admin/order/list` + `/detail/{orderNo}`）、`ReservationOrderService.pageOrdersForAdmin` / `getOrderDetailForAdmin` 及实现。`ReservationQueryDTO` **原本就为此预留**（注释写着「承载『我的预约』与『运营订单查询』」，`userId` 字段标着「仅运营端使用」），只需在 Service 层放开 `userId` 强制过滤并补 `orderNo` / 时间范围筛选。实测：查到 **412 条**跨用户订单；`status` / `orderNo` 筛选正确；详情含跨表 `sessionTitle`。**权限边界实测**：C 端 token 打该接口返回 `10010 无权访问运营端接口`，无 token 返回 `401` |
| 3 | ~~运营看板接口缺失~~ → **已于 2026-09-17 实现** | B 端看板可用（接口 + 预聚合表 + 定时汇总任务） | `DashboardController`、`DailyStatRollupTask`、`DailyStatMapper` |
| 4 | ~~AI 文档列表/删除接口缺失~~ → **已于 2026-09-17 实现** | B 端知识库管理可用 | `AdminAiDocumentController`、`AiDocumentAdminServiceImpl`（删除会一并清理向量与分块） |
| 5 | AI 问答会话与消息未落库 | 无问答日志，反馈无处存 | `t_ai_chat_session` / `t_ai_chat_message` 无实体、无 Mapper、无写入 |
| 6 | 用户反馈持久化 | 反馈接口空转 | `AiChatServiceImpl.java:534` TODO |
| 7 | 真实短信 / 站内信通知 | 验证码、候补成功通知靠日志 | `AuthServiceImpl.java:157`、`OrderPaymentServiceImpl.java:135`、`ReservationOrderServiceImpl.java:909` TODO |
| 8 | ~~孤儿库存 Key 主动扫描~~ → **已于 2026-10-06 实现** | 修复前：库存 Key 只能靠 TTL 自然过期，场次提前下架 / Redis 数据异常时会残留占用内存 | 实现 `StockReconcileTask.cleanOrphanStockKeys()`：`SCAN stock:*` → 按 sessionId 分组 → **一次 IN 查询**批量取场次（避免 N+1）→ 判定孤儿（场次已删 / `FINISHED` / `OFFLINE` / 已过停售时间）→ 批量删除。⚠️ 新增 `RedisUtil.scan()`（用 `SCAN` 不用 `KEYS`，后者会阻塞 Redis 单线程）；⚠️ **必须跳过 `stock:ready:{sessionId}`** —— 它也匹配 `stock:*` 前缀，靠校验第二段是否为纯数字过滤。实测：造「1 个孤儿 Key + 1 个 `stock:ready:` 干扰项」→ 日志 `扫描 3 个，删除 1 个`，孤儿被删、干扰项保留 |
| 9 | ~~**缺少集成测试**~~ → **已于 2026-10-06 补上关键 4 例** | 单测（Mockito）验不了「跨组件协作」：Lua 的原子性、DB 条件更新的并发行为、事务回滚——这些机制<b>在单测里根本没被执行</b>。现已补齐这 4 块 | 新增 `src/test/java/.../integration/` 下 4 个 `*IT.java`：**① Lua 防超卖**（100 并发抢 10 张）、**② 并发取消只回补一次**、**③ 支付回调事务回滚**（固化 #20）、**④ 抢票幂等**（同 requestId 只落 1 单）。⚠️ **与单测隔离**：Surefire 只扫 `*Test.java`、Failsafe 只扫 `*IT.java`，故 `mvn test` 仍只跑 53 个纯单测（**不需要中间件**），集成测试走 `mvn verify`（**需要 MySQL + Redis**）。实测：`mvn verify` 4/4 通过，其中「100 并发抢 10 张」得到 `成功=10, 剩余=0`，守恒成立。**断言用「守恒」而非「恰好 10 单」** —— 后者会被限购/幂等等其他校验干扰导致假阴性 |
| 10 | ~~JMeter 压测脚本与报告~~ → **已于 2026-09-17 产出** | 压测数据有出处，可复现 | `jmeter/smart-reserve-reservation.jmx`、`docs/03-压测与调优报告.md`、`tools/loadtest/`（其中 JMeter 本机未安装，实测用 JDK21 虚拟线程等价实现，`.jmx` 待装 JMeter 后运行） |
| 11 | 微服务 / Nacos / Gateway / K8s | 仅文档参考实现，未落地 | `docs/microservices/`，`pom.xml` 仍单模块 |
| 12 | ~~日志文件 Appender 未生效~~ → **已于 2026-09-17 修复** | `logs/*.log` 正常落盘，控制台也刷屏不再 | dev profile 的 root 只挂了 CONSOLE，`ASYNC_FILE`/`ASYNC_ERROR` 定义了却从未被引用；已给 dev 挂上并统一级别为 INFO+ |
| 13 | ~~场次**列表**接口不返回 `canReserve`~~ → **已于 2026-10-06 修复** | 修复前：列表页无法置灰「已售罄 / 未开售」场次，只有详情页有该字段。修复后：列表与详情共用同一套判断，两处结论保证一致 | 根因是 `judgeReservable(vo, session, totalRemaining)` 要求传 `SessionInfo` **实体**，而列表在 `PageResult.of(result, SessionVO::from)` 后只剩 VO、拿不到实体，因此当初没能调用。改为只吃 `SessionVO`（判断所需的 `status` / 售卖时间 / 余票 VO 里都有），并在 `pageSessions` 的循环里于 `fillRemainingStock` 之后调用。**零额外开销**（纯内存判断，不增加 DB/Redis 查询）。实测：未开售场景下列表与详情均返回 `canReserve=false` + 相同原因文案 |
| 14 | ~~**`t_stock_flow` 只读不写 → 库存对账必然报假警报**~~ → **已于 2026-09-28 修复** | 修复后对账恢复有效性：由「每轮 5 条 ERROR」变为 `[库存对账] 已校验 5 个票种，流水与已售库存完全一致 ✓` | 新增 `common/enums/StockChangeType`（1预扣/2释放/3扣减/4回补）+ `ReservationOrderServiceImpl.recordStockFlow()`，在出票扣减写 `type=3`、库存回补写 `type=4`；历史数据已补录。实测：真实下单 → 流水自动写入（雪花 ID 可证为代码所写）→ 取消订单 → 回补流水 → 账目配平 |
| 15 | ~~已 `ON_SALE(30)` 但库存键缺失的场次不会被补预热~~ → **已于 2026-10-06 修复** | 修复前：这类场次用户抢票一直拿到 `STOCK_NOT_READY`，且**永远不会自愈**，必须人工 `SET` 才能恢复 | 根因：正常路径预热失败会把状态回滚到 20，所以「放票中但无库存键」只能由**异常**产生（Redis 数据丢失 / 运维手工改状态 / TTL 被设过短）。新增 `SessionSaleTask.repairMissingPreheat()`（60 秒一次）：查 `status=30 AND sale_end_time > now` → 逐票种 `hasKey` 判断 → **只补缺失的**。⚠️ **绝不能覆盖已存在的 Key** —— 它可能已被扣减（如放了 100 卖了 30，值是 70），覆盖会把卖掉的票「复活」导致超卖。实测：删掉库存键后任务打出 `库存键缺失，已补写: available=98`（= total 100 − sold 2，口径正确） |
| 16 | **瞬时建连风暴下 35% 连接被拒** | 秒杀场景第一波流量直接打爆 TCP accept 队列，用户看到「连接失败」而非业务提示 | JMeter ramp=1s（1000 平台线程）实测 350 个 `Connection refused`；ramp=5s 则 0 错误、P50 从 860ms 降到 10ms。详见 `docs/03-压测与调优报告.md`「四·补」。**⚠️ 已加应对（2026-10-05）：`application.yml` 配置 `tomcat.accept-count=1000`、`max-connections=10000`、`max-threads=500`，但尚未复测验证** |
| 17 | Sentinel 限流点在**业务方法内**而非网关 | 连接与鉴权开销已经发生才被拒，削峰效果打折 | `@SentinelResource` 标在 `ReservationController.submitReservation` 上；建议前置到网关层 |
| 18 | ~~**`OrderStatus` 流转白名单未落地 → 状态流转只有 SQL CAS 单保险**~~ → **已于 2026-10-05 修复** | 修复前：CAS 的 `WHERE id=? AND status=?` 只保证「从预期状态出发」，**不校验目标状态是否合法** —— `UPDATE ... SET status=10 WHERE id=? AND status=40`（已核销 → 待支付，非法）会**执行成功**并产生脏数据。修复后：6 处流转点全部「先过白名单、再走 CAS」 | 新增 `OrderStatus.checkAnyTransferTo(Set, target)`（源状态不确定场景，如支付回调的 `status IN (10,20)`）；`ReservationOrderServiceImpl` 5 处 + `OrderPaymentServiceImpl` 1 处补 `checkTransferTo`。实测 5 个流转点端到端通过（`0→10` / `10→20` / `20→30` / `10→50` / `10→60`），`mvn test` 53/53。⚠️ 原引用的 `ReservationOrder.java:64-70` 已随注释精简删除 |
| 19 | ~~**`locked_stock` 恒为 0 → 库存对账的「预扣堆积」告警永久失效**~~ → **已于 2026-10-05 修复** | 修复前：`selectStaleLockedStock()` 的 `WHERE locked_stock > 0` 恒为空集 → `checkStaleLockedStock()` **永不告警**（MQ 丢消息 / 消费堆积将无人发现）。修复后：改用「长时间停留在 `0 已受理` 的订单」判断，告警能力恢复 | 删除零调用的 `TicketTypeMapper.increaseLockedStock()` / `confirmLockedToSold()` 与失效的 `selectStaleLockedStock()`；新增 `ReservationOrderMapper.selectStaleCreatedOrders()`；`StockReconcileTask` 改用新判据并输出 `orderNo`/用户/场次等排查信息。实测：旧判据命中 **0 行**（证明确实失效）；造一条堆积订单后对账任务真实打出 ERROR 告警。⚠️ **未采用 `t_stock_flow` 判据** —— 其 `1预扣`/`2释放` 枚举值全项目从未写入，无预扣痕迹可用 |
| 20 | ~~`handlePaymentCallback` 的 `@Transactional` **从未生效**（同类自调用）~~ → **已于 2026-10-05 修复** | 修复前：唯一调用方是同类内部的 `mockPaySuccess`（`this.` 调用绕过 AOP 代理），注解从未生效；当时行为正确**仅因外层恰好也开了事务**。**若有人删掉 `mockPaySuccess` 的注解**，支付流水 CAS 与订单状态更新会静默失去原子性，且不报错 | 抽出独立的 `OrderPaymentService` + `OrderPaymentServiceImpl`，改为跨类调用走代理（参照 `OrderPersistenceService` 的既有模式）。验证：`mvn test` 53/53；端到端订单 `10→30` 且 `pay_time` 落库；**事务回滚铁证** —— 构造「流水存在 + 订单不存在」→ 回调抛 `ORDER_NOT_FOUND` → 查库确认 `markPaidCas` 的写入被回滚（`status` 仍为 0、`channel_trade_no` 仍为 NULL） |
| 21 | 库存读取为**逐票种单键 GET**，调用次数被放大 | 场次详情 = N 次 Redis 往返；列表页 = **M × N 次**（`size=10` × 3 票种 = 最多 30 次）。本机 RTT ≈ 0.1ms 无感，但迁到独立 / 云 Redis（RTT 1–2ms）后列表页可达 **30–60ms** | `SessionServiceImpl.readRemainingStock()` 用单键 `redisUtil.get()`；`RedisUtil` **无任何批量读方法**（只有 `delete(Collection)` 是批量的）。**方案**：加 `multiGet()` 走 MGET，把 N 次压成 1 次。⚠️ MGET 要求所有 key 同 slot，而 `stock:session:1001:ticket:2001` 无 hash tag，**上 Redis Cluster 会报 CROSSSLOT**，须先把 key 改成 `stock:session:{1001}:ticket:2001`。**决定（2026-09-29）暂不优化**：缺口 #16 实测瓶颈是 TCP accept 队列（P50 860ms），与此差三个数量级；待压测中 Redis 段 RT 占比 > 20% 再动 |
| 22 | ~~`getSessionDetail(sessionId, userId)` 的 `userId` 是**死参数**~~ → **已于 2026-10-06 修复** | 修复前：C 端专门用 `UserContext.getUserId()` 取出来传进去，但方法体与 `judgeReservable` **均未使用**；留一个不生效的参数，下一个人会误以为「限购判断已在此生效」。修复后：参数已移除，并在接口 javadoc 里写明「`canReserve` 只依赖场次状态/时间/余票，与用户无关」 | 改动 4 处：`SessionService` 接口签名、`SessionServiceImpl` 实现、`SessionController`（连带删掉取 userId 的语句与 `UserContext` 未用 import）、`SessionAdminController`（原来传 `null`）。`mvn test` 53/53 |
| 23 | ~~**候补「超时顺延」功能完全未实现**~~ → **已于 2026-10-06 修复** | 修复前：递补用户超时未支付时，名额**永远挂在他名下**，后面排队的人**永远等不到**，且无任何告警（静默失效）。修复后：超时记录自动回收并顺延下一位 | **实际根因比「功能没写」更精确 —— 零件全齐，只缺一根「线」**：`WaitlistMapper.selectExpiredPromotions()`（注释写着「定时兜底任务使用」）、`WaitlistServiceImpl.handlePromotionTimeout()`（CAS 2→4）、`promoteNext()`、配置项 `waitlistPayTimeoutMinutes` **全部已实现，但前两者 0 调用** —— 缺的是把它们串起来的定时任务。新增 `task/WaitlistTimeoutTask`（60 秒一次，与 `OrderTimeoutFallbackTask` 一致）。⚠️ **顺延必须在事务外**：`handlePromotionTimeout` 是 `@Transactional`，而 `promoteNext` 会加分布式锁 + 预扣库存，塞进同一事务会造成锁嵌套 + 长事务（该约束原本就写在方法注释里）。实测：造「1 条超时 + 1 条排队」→ 定时任务打出 `名额已顺延: nextUserId=2`，DB 状态 `2→4` 与 `1→2`、库存 `99→98`、队列清空，全链路打通。顺带修正 `promoteNext` 实现注释（返回值是 **userId** 而非候补记录 id） |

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
| 验证副产品 | — | 日志一落盘就抓到真问题：`StockReconcileTask` 每轮报 4 个票种不一致（见缺口 #14，**已于 2026-09-28 修复**）——**改之前这些 ERROR 只闪一下控制台就没了** |

**联调中发现并修复的 Bug**：

| 严重度 | 问题 | 根因 | 修复 |
| --- | --- | --- | --- |
| **P0** | **免费订单（金额 0）永久卡在「支付中」** | `createPayment` 对免费订单只做 `10→20` 的 CAS 就返回 `FREE_xxx`，既无支付流水也无回调，而 `payable`/`cancellable` 都只认状态 `10` —— 用户既付不了款也取消不掉，永远拿不到可用票券；代码注释却写着「直接置为已支付」 | `createPayment` 在免费分支里补上 `updateStatusForPaidCas` 把订单推到 `30 已支付`；前端 `handlePay` 识别 `FREE_` 前缀后不再调模拟回调。已补单元回归测试 |
| **P1** | **场次过期后状态永远停在「放票中」**（页面自相矛盾：标签显示「放票中」，横幅却显示「该场次已停止预约」） | `SessionInfoMapper.selectSessionsToFinish` 的 SQL 只 `SELECT id, session_no`，**漏查 `status`**；而 `SessionSaleTask.finishExpiredSessions` 拿 `session.getStatus()` 当 CAS 旧值 → 生成的 SQL 是 `WHERE status = NULL`（MySQL 中 `= NULL` 恒不成立）→ 影响行数恒为 0。又因失败分支写的是 `if (rows > 0) log(...)`，**连日志都不打**，属典型「静默失败」，功能自上线起从未生效 | SQL 补查 `status` 字段；CAS 未命中时补 `log.warn`。实测：8 个已过期 9~11 天的场次一次性置为「已结束」，页面标签与横幅恢复一致，第二轮任务不重复执行（幂等） |
| **P1** | **库存对账永久假警报**（每 5 分钟刷 5 条 ERROR，真问题会被淹没） | 见上方缺口 #14：`t_stock_flow` 从未被写入 | 见缺口 #14：新增 `StockChangeType` 枚举 + `recordStockFlow()`；历史数据补录。**注意**：回补流水只在 `rollbackStock` 真正生效（`rows > 0`）时才写，否则重复回补会多记一笔导致流水净额反向偏差 |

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
