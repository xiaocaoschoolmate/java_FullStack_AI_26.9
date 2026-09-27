# Docker 多阶段构建与容器化部署

## 一、为什么需要多阶段构建？

### 1.1 单阶段构建的问题

```dockerfile
# ❌ 单阶段构建（不推荐）
FROM eclipse-temurin:21-jdk    # JDK 镜像 = 800MB
WORKDIR /app
COPY . .
RUN ./mvnw clean package        # 编译需要 Maven + JDK
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
```

**问题：**
- 最终镜像包含 **JDK + Maven + 源码 + 编译产物**，体积巨大（~800MB）
- 镜像包含 `gcc`、`git` 等编译工具，**攻击面大**
- 每次构建都重新下载依赖，**速度慢**

### 1.2 多阶段构建的优势

```dockerfile
# ✅ 多阶段构建（推荐）
FROM maven:3.9.4-eclipse-temurin-21-alpine AS builder   # 编译阶段
WORKDIR /build
COPY pom.xml .
RUN mvn dependency:go-offline    # 缓存依赖
COPY src/ src/
RUN mvn clean package            # 编译出 JAR

FROM eclipse-temurin:21-jre-alpine                      # 运行阶段
WORKDIR /app
COPY --from=builder /build/target/*.jar app.jar          # 只复制产物
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
```

**优势：**
| 维度 | 单阶段 | 多阶段 |
|------|--------|--------|
| 镜像体积 | ~800MB | ~150MB |
| 包含工具 | JDK + Maven + gcc | 仅 JRE |
| 攻击面 | 大 | 小 |
| 构建缓存 | 无 | 依赖层可复用 |

---

## 二、多阶段构建原理解析

### 2.1 构建层（Layer）缓存机制

```
Docker 镜像分层结构：

Layer 1: FROM eclipse-temurin:21-jre-alpine    (基础镜像，共享缓存)
Layer 2: WORKDIR /app                          (元数据，几乎不占用)
Layer 3: COPY --from=builder /build/target/*.jar app.jar  (应用代码，经常变动)
Layer 4: EXPOSE 8080                           (元数据)
Layer 5: ENTRYPOINT [...]                      (元数据)
```

**缓存规则：**
- 某一层不变 → 直接使用缓存，不重新构建
- 某一层变动 → 该层及之后的所有层重新构建

**优化技巧：**
```dockerfile
# ✅ 优化：先复制 pom.xml（不常变），再复制 src（常变）
COPY pom.xml .
RUN mvn dependency:go-offline    # 这一层缓存住，下次构建复用
COPY src/ src/                    # 只有 src 变时才重新编译
RUN mvn clean package
```

### 2.2 跨阶段复制（COPY --from）

```dockerfile
# 从 builder 阶段复制编译产物
COPY --from=builder /build/target/*.jar app.jar

# 也可以复制特定文件
COPY --from=builder /build/target/dependency/BOOT-INF/lib /app/lib
COPY --from=builder /build/target/dependency/META-INF /app/META-INF
COPY --from=builder /build/target/dependency/BOOT-INF/classes /app
```

**为什么能减小体积？**
- 编译阶段产生的 `.class` 文件、`target/` 目录、Maven 仓库不会被带到最终镜像
- 最终镜像只包含一个 `app.jar`（约 50MB）+ JRE（约 100MB）

---

## 三、Dockerfile 关键设计决策

### 3.1 为什么用 Alpine Linux？

| 基础镜像 | 大小 | 特点 |
|----------|------|------|
| Ubuntu | ~80MB | 工具齐全，适合调试 |
| Debian Slim | ~60MB | 比 Ubuntu 精简 |
| **Alpine** | **~5MB** | **最小，musl libc，适合生产** |

**Alpine 的注意事项：**
- 使用 `musl libc` 而非 `glibc`，某些 Native 库可能不兼容
- 包管理器是 `apk` 而非 `apt`
- 调试工具少（`bash` 需要额外安装）

### 3.2 为什么用非 root 用户？

```dockerfile
RUN addgroup -S smartreserve && adduser -S smartreserve -G smartreserve
USER smartreserve
```

**安全原理：**
- 容器逃逸（Container Escape）时，攻击者获得的是容器内用户的权限
- root 用户逃逸 → 宿主机的 root（最危险）
- 普通用户逃逸 → 宿主机的普通用户（危害有限）

### 3.3 为什么设置 HEALTHCHECK？

```dockerfile
HEALTHCHECK --interval=30s --timeout=3s --start-period=60s --retries=3 \
    CMD wget --spider http://localhost:8080/actuator/health || exit 1
```

**作用：**
- Docker 自动检测容器是否**业务健康**（而非仅进程存活）
- 配合 `docker-compose` 的 `depends_on.condition: service_healthy`
- Kubernetes 的 `livenessProbe` 和 `readinessProbe`

---

## 四、docker-compose 编排详解

### 4.1 服务启动顺序

```yaml
depends_on:
  - mysql
  - redis
```

**注意：** `depends_on` 只保证**容器启动顺序**，不保证**服务就绪**。

**解决方案：** 使用 `condition: service_healthy`
```yaml
depends_on:
  mysql:
    condition: service_healthy  # 等待 MySQL 健康检查通过
```

### 4.2 环境变量注入

```yaml
environment:
  AI_API_KEY: ${AI_API_KEY:-not-configured}
```

**语法解析：**
- `${AI_API_KEY}` → 读取宿主机环境变量
- `${AI_API_KEY:-not-configured}` → 如果未设置，使用默认值

**使用方式：**
```bash
# 方式1：导出环境变量
export AI_API_KEY=your-key

# 方式2：启动时传入
docker-compose up -d -e AI_API_KEY=your-key

# 方式3：使用 .env 文件
echo "AI_API_KEY=your-key" > .env
docker-compose up -d
```

### 4.3 资源限制

```yaml
deploy:
  resources:
    limits:
      cpus: '1.0'       # 最多使用 1 核 CPU
      memory: 512M      # 最多使用 512MB 内存
    reservations:
      cpus: '0.25'      # 预留 0.25 核
      memory: 256M      # 预留 256MB
```

**为什么重要？**
- 防止某个服务内存泄漏导致宿主机 OOM
- 容器编排（K8s）需要根据资源限制做调度决策

---

## 五、常用命令速查

```bash
# 构建全部镜像
docker-compose build

# 启动全部服务（后台）
docker-compose up -d

# 启动单个服务
docker-compose up -d ticket-service

# 查看实时日志
docker-compose logs -f

# 查看单个服务日志
docker-compose logs -f ticket-service

# 进入容器内部
docker-compose exec ticket-service sh

# 停止全部服务
docker-compose down

# 停止并删除数据卷（⚠️ 数据丢失）
docker-compose down -v

# 重启服务
docker-compose restart ticket-service

# 查看资源占用
docker stats
```
