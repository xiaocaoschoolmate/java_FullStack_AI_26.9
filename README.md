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
