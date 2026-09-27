# =============================================================================
# Dockerfile - 多阶段构建（Multi-Stage Build）
# =============================================================================
# 目标：构建出体积最小的生产镜像
# 原理：
#   Stage 1（Build）：用完整的 JDK + Maven 编译源码，产出可执行 JAR
#   Stage 2（Runtime）：用精简的 JRE 运行 JAR，不包含编译工具
#
# 体积对比：
#   单阶段（JDK）    → ~800MB
#   多阶段（JRE）    → ~150MB（缩小 80%）
#   多阶段（Alpine） → ~80MB（缩小 90%）
# =============================================================================

# =============================================================================
# Stage 1: 构建阶段（Build Stage）
# =============================================================================
# 使用 Maven 官方镜像（内含 JDK + Maven）
FROM maven:3.9.4-eclipse-temurin-21-alpine AS builder

# 设置工作目录
WORKDIR /build

# 先复制 pom.xml 和依赖管理文件（利用 Docker 缓存层）
# 原理：pom.xml 不常变动，可以缓存这一层，下次构建时如果依赖没变，直接复用
COPY pom.xml .
COPY .mvn/ .mvn/
COPY mvnw .

# 下载依赖（单独一层，缓存加速）
# -DskipTests：跳过测试（构建阶段不需要跑测试）
# dependency:go-offline：预下载所有依赖到本地仓库
RUN ./mvnw dependency:go-offline -B -q

# 复制源码（这一层经常变动，放在后面）
COPY src/ src/

# 编译打包（跳过测试，只编译主代码）
# -B：Batch mode（非交互式，适合 CI/CD）
# -DskipTests：跳过测试（测试在 CI 流水线单独跑）
RUN ./mvnw clean package -B -DskipTests \
    && mkdir -p target/dependency \
    && cd target/dependency \
    && jar -xf ../*.jar  # 解压 JAR，方便分层构建

# =============================================================================
# Stage 2: 运行阶段（Runtime Stage）
# =============================================================================
# 使用 Eclipse Temurin JRE（官方维护的 OpenJRE，比 Oracle 更轻量）
FROM eclipse-temurin:21-jre-alpine

# 为什么用 Alpine Linux？
#   - 体积最小（基础镜像只有 5MB）
#   - 安全性高（攻击面小，无多余工具）
#   - 适合容器环境（用 musl libc 替代 glibc）

# 创建非 root 用户（安全最佳实践）
# 原理：容器逃逸后，攻击者拿到的权限是容器内用户的权限
RUN addgroup -S smartreserve && adduser -S smartreserve -G smartreserve

# 设置工作目录
WORKDIR /app

# 从构建阶段复制 JAR 文件
# --from=builder：从 Stage 1 的 builder 阶段复制
COPY --from=builder /build/target/*.jar app.jar

# 或者分层复制（更细粒度缓存）：
# COPY --from=builder /build/target/dependency/BOOT-INF/lib /app/lib
# COPY --from=builder /build/target/dependency/META-INF /app/META-INF
# COPY --from=builder /build/target/dependency/BOOT-INF/classes /app

# 修改文件所有者
RUN chown -R smartreserve:smartreserve /app

# 切换到非 root 用户
USER smartreserve

# 暴露端口（声明式，实际映射用 docker run -p）
EXPOSE 8080

# JVM 参数优化（容器环境）
# -XX:+UseContainerSupport：让 JVM 识别容器内存限制
# -XX:MaxRAMPercentage：按容器内存百分比分配堆内存
# -Djava.security.egd：加速随机数生成（避免阻塞）
ENV JAVA_OPTS="-XX:+UseContainerSupport \
               -XX:MaxRAMPercentage=75.0 \
               -XX:InitialRAMPercentage=50.0 \
               -Djava.security.egd=file:/dev/./urandom \
               -Dspring.output.ansi.enabled=ALWAYS \
               -Dfile.encoding=UTF-8"

# 健康检查（Docker 自动检测容器是否存活）
# --interval：检查间隔
# --timeout：超时时间
# --start-period：启动宽限期（应用启动需要时间）
# --retries：失败重试次数
HEALTHCHECK --interval=30s --timeout=3s --start-period=60s --retries=3 \
    CMD wget --no-verbose --tries=1 --spider http://localhost:8080/actuator/health || exit 1

# 启动命令
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]
