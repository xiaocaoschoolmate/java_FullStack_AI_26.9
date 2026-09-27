# Gateway 网关设计详解

## 一、为什么需要网关？

### 1.1 单体 vs 微服务的入口差异

```
单体时代：
  浏览器 ──▶ localhost:8080/api/sessions/list
         ──▶ localhost:8080/api/orders/create
         ──▶ localhost:8080/api/ai/ask
         （一个端口，一个应用）

微服务时代（没有网关）：
  浏览器 ──▶ localhost:8081/api/sessions/list  （票务服务）
         ──▶ localhost:8082/api/orders/create  （订单服务）
         ──▶ localhost:8083/api/ai/ask        （客服服务）
         （前端要记住 N 个地址，跨域问题，每个服务都要做鉴权）

微服务时代（有网关）：
  浏览器 ──▶ localhost:8080/api/sessions/list ──┐
         ──▶ localhost:8080/api/orders/create ──┼──▶ Gateway ──▶ 转发到对应服务
         ──▶ localhost:8080/api/ai/ask        ──┘
         （前端只认一个地址，网关负责路由）
```

### 1.2 网关的核心价值

| 价值 | 说明 |
|------|------|
| **统一入口** | 前端只对接一个地址，后端服务自由拆分/合并 |
| **路由转发** | 根据 URL 路径自动分发到不同服务 |
| **鉴权认证** | JWT 验证统一在网关做，业务服务只读 Header |
| **限流保护** | 恶意流量在网关就被拦截，保护后端集群 |
| **日志追踪** | 统一记录请求日志，生成 TraceID 全链路传递 |
| **跨域处理** | CORS 统一配置，业务服务不感知 |

---

## 二、路由配置详解

### 2.1 路由三要素

```yaml
spring:
  cloud:
    gateway:
      routes:
        - id: ticket-service-route      # 路由唯一标识
          uri: lb://ticket-service      # 目标服务（lb = 负载均衡）
          predicates:                   # 匹配条件（满足才转发）
            - Path=/api/sessions/**
          filters:                      # 过滤器（对请求/响应加工）
            - StripPrefix=1             # 去掉 /api 前缀
```

### 2.2 常用 Predicate（断言）

| Predicate | 示例 | 说明 |
|-----------|------|------|
| Path | `- Path=/api/sessions/**` | 路径匹配 |
| Method | `- Method=GET,POST` | HTTP 方法匹配 |
| Header | `- Header=X-Api-Version, v2` | 请求头匹配 |
| Query | `- Query=foo, ba.` | URL 参数匹配（正则） |
| After | `- After=2024-01-01T00:00:00+08:00[Asia/Shanghai]` | 时间之后生效（灰度发布） |
| Weight | `- Weight=group1, 8` | 权重分配（AB 测试） |

### 2.3 常用 Filter（过滤器）

| Filter | 示例 | 说明 |
|--------|------|------|
| StripPrefix | `- StripPrefix=1` | 去掉 N 级路径前缀 |
| AddRequestHeader | `- AddRequestHeader=X-User-Id, 123` | 添加请求头 |
| AddResponseHeader | `- AddResponseHeader=X-Version, 1.0` | 添加响应头 |
| RewritePath | `- RewritePath=/api/(?<segment>.*), /$\{segment}` | 重写路径 |
| Retry | `- name: Retry` | 失败重试 |
| RequestRateLimiter | `- name: RequestRateLimiter` | 限流（基于 Redis） |
| CircuitBreaker | `- name: CircuitBreaker` | 熔断（配合 Resilience4j） |

---

## 三、GlobalFilter 执行顺序

```
请求进入
    │
    ▼
┌─────────────────┐  Ordered.HIGHEST_PRECEDENCE (-2147483648)
│ 负载均衡过滤器    │  （选择后端实例）
│ (ReactiveLoadBalancerClientFilter)
└─────────────────┘
    │
    ▼
┌─────────────────┐  -100
│ JWT 鉴权过滤器   │  （验证 Token，失败返回 401）
│ JwtAuthGlobalFilter
└─────────────────┘
    │
    ▼
┌─────────────────┐  -50
│ 请求日志过滤器   │  （生成 TraceID，记录耗时）
│ RequestLogGlobalFilter
└─────────────────┘
    │
    ▼
┌─────────────────┐  -1
│ Sentinel 限流   │  （触发限流返回 429）
│ SentinelGatewayFilter
└─────────────────┘
    │
    ▼
┌─────────────────┐
│ 路由过滤器       │  （StripPrefix、AddHeader...）
│ (Route Filter)
└─────────────────┘
    │
    ▼
  转发到后端服务
```

---

## 四、JWT 鉴权流程

```
用户登录
    │
    ▼
┌──────────────┐
│  Auth Service │  验证用户名密码，生成 JWT Token
│   (或网关)    │  Token 包含: userId, username, role, exp
└──────┬───────┘
       │ 返回 Token
       ▼
    浏览器存储 Token（LocalStorage / Cookie）
       │
       │ 后续请求携带 Header: Authorization: Bearer <token>
       ▼
┌──────────────┐
│   Gateway    │  1. 提取 Bearer Token
│              │  2. 验证签名和过期时间
│              │  3. 解析 userId/username/role
│              │  4. 写入请求头 X-User-Id/X-User-Name/X-User-Role
└──────┬───────┘
       │ 转发（携带用户信息的请求头）
       ▼
┌──────────────┐
│  Ticket/Order │  从 Header 读取用户信息，无需再次验签
│   Service    │  （因为网关已经验证过了）
└──────────────┘
```

**为什么业务服务不直接验签？**
- 网关统一验签，避免每个服务重复写 JWT 逻辑
- 业务服务只读 Header，代码更简洁
- 更换鉴权方案（如 OAuth2）只需改网关

---

## 五、Sentinel 网关限流 vs 服务限流

| 维度 | 网关层限流 | 服务层限流 |
|------|-----------|-----------|
| **拦截时机** | 最早（请求刚进入） | 较晚（已路由到服务） |
| **保护范围** | 整个集群 | 单个服务实例 |
| **配置位置** | Gateway 统一配置 | 各服务分别配置 |
| **粒度** | 粗（按路由、IP） | 细（按接口、用户） |
| **资源消耗** | 低（不执行业务逻辑） | 高（已占用连接/线程） |

**最佳实践：**
- **网关层**：做粗粒度限流（总 QPS、IP 黑名单）
- **服务层**：做细粒度限流（用户级、接口级、熔断降级）

---

## 六、网关高可用

```
                    ┌─────────────┐
                    │    Nginx    │  （L7 负载均衡）
                    │  (双机热备)  │
                    └──────┬──────┘
                           │
              ┌────────────┼────────────┐
              │            │            │
       ┌──────▼──────┐ ┌──▼───┐ ┌──────▼──────┐
       │ Gateway-1   │ │ GW-2 │ │  Gateway-3  │
       │  (8080)     │ │(8080)│ │   (8080)    │
       └──────┬──────┘ └─┬────┘ └──────┬──────┘
              │          │             │
              └──────────┼─────────────┘
                         │
                    ┌────▼────┐
                    │  Nacos  │  （服务发现，动态剔除故障节点）
                    └─────────┘
```

**Gateway 是无状态服务**，可以水平扩展任意副本：
- Nginx 轮询分发到多个 Gateway
- Gateway 从 Nacos 获取后端服务列表
- 某个 Gateway 故障 → Nacos 心跳检测 → 自动剔除
