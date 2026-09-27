# Kubernetes 部署详解

## 一、Pod / Service / Deployment 的关系

### 1.1 三层抽象

```
┌─────────────────────────────────────────────────────────────┐
│                        Deployment                            │
│                  （期望状态：3 个副本）                         │
│  ┌─────────────────────────────────────────────────────┐    │
│  │                    ReplicaSet                        │    │
│  │              （实际状态管理：维持 3 个 Pod）            │    │
│  │  ┌─────────┐    ┌─────────┐    ┌─────────┐         │    │
│  │  │  Pod-1  │    │  Pod-2  │    │  Pod-3  │         │    │
│  │  │(ticket) │    │(ticket) │    │(ticket) │         │    │
│  │  │ IP: 10.1│    │ IP: 10.2│    │ IP: 10.3│         │    │
│  │  └────┬────┘    └────┬────┘    └────┬────┘         │    │
│  │       │              │              │               │    │
│  │       └──────────────┼──────────────┘               │    │
│  │                      │                               │    │
│  └──────────────────────┼───────────────────────────────┘    │
│                         │                                    │
│  ┌──────────────────────▼───────────────────────────────┐    │
│  │                  Service                              │    │
│  │         ClusterIP: 10.96.123.456                     │    │
│  │              Port: 8081                               │    │
│  │  功能：负载均衡 + 服务发现（Pod IP 变了不影响访问）      │    │
│  └───────────────────────────────────────────────────────┘    │
└─────────────────────────────────────────────────────────────┘
```

### 1.2 各层职责

| 资源 | 职责 | 类比 |
|------|------|------|
| **Pod** | 最小调度单元，包含一个或多个容器 | 员工（实际干活的人） |
| **ReplicaSet** | 维持指定数量的 Pod 运行 | 班长（确保有 N 个人在岗） |
| **Deployment** | 声明式管理 ReplicaSet，支持滚动更新/回滚 | 经理（管班长，负责招聘/解雇） |
| **Service** | 为一组 Pod 提供稳定的网络入口 | 前台总机（客户只记总机号） |

### 1.3 为什么需要这么多层？

```
直接管理 Pod 的问题：
  Pod 挂了 → IP 变了 → 其他服务找不到它 → 手动修改配置

Deployment + Service 的优势：
  Pod 挂了 → ReplicaSet 自动创建新 Pod → Service 自动发现新 Pod IP
  → 其他服务通过 Service 名访问，完全无感知
```

---

## 二、K8s 资源对象详解

### 2.1 Pod 生命周期

```
Pending → ContainerCreating → Running → Succeeded/Failed
   │
   │ 调度失败（资源不足、节点选择器不匹配）
   ▼
Failed
```

**Pod 状态：**
| 状态 | 说明 |
|------|------|
| Pending | 已创建，正在调度/拉取镜像 |
| ContainerCreating | 正在创建容器 |
| Running | 容器运行中 |
| Succeeded | 容器正常退出（一次性任务） |
| Failed | 容器异常退出 |
| CrashLoopBackOff | 反复崩溃重启（需排查日志） |
| OOMKilled | 内存超限被强制终止 |

### 2.2 Service 类型对比

| 类型 | 访问方式 | 适用场景 |
|------|----------|----------|
| **ClusterIP** | 集群内部：`<service-name>.<namespace>.svc.cluster.local` | 微服务间调用 |
| **NodePort** | `<NodeIP>:<NodePort>` | 开发测试 |
| **LoadBalancer** | 云厂商提供的公网 IP | 生产环境外部访问 |
| **ExternalName** | 映射到外部 DNS | 访问集群外服务 |

### 2.3 滚动更新原理

```
当前状态：3 个旧版本 Pod

Step 1: 创建 1 个新版本 Pod（maxSurge=25% → 最多 4 个）
   [Old] [Old] [Old] [New]

Step 2: 新 Pod Ready 后，删除 1 个旧 Pod
   [Old] [Old] [New]

Step 3: 重复直到全部更新
   [New] [New] [New]

失败回滚：
   kubectl rollout undo deployment/ticket-service
```

---

## 三、常用 K8s 命令

```bash
# ========== 部署 ==========
# 应用全部配置
kubectl apply -f k8s/

# 应用单个文件
kubectl apply -f 04-deployment.yaml

# 查看 Deployment
kubectl get deployment -n smart-reserve

# 查看 Pod
kubectl get pod -n smart-reserve -o wide

# 查看 Pod 详情（事件、状态）
kubectl describe pod <pod-name> -n smart-reserve

# ========== 日志 ==========
# 查看 Pod 日志
kubectl logs <pod-name> -n smart-reserve

# 实时跟踪日志
kubectl logs -f <pod-name> -n smart-reserve

# 查看之前崩溃的 Pod 日志
kubectl logs <pod-name> -n smart-reserve --previous

# ========== 扩缩容 ==========
# 手动扩容到 5 个副本
kubectl scale deployment ticket-service --replicas=5 -n smart-reserve

# 查看 HPA 状态
kubectl get hpa -n smart-reserve

# ========== 更新 ==========
# 更新镜像版本
kubectl set image deployment/ticket-service ticket-service=smart-reserve/ticket-service:1.1.0 -n smart-reserve

# 查看滚动更新状态
kubectl rollout status deployment/ticket-service -n smart-reserve

# 回滚到上一个版本
kubectl rollout undo deployment/ticket-service -n smart-reserve

# ========== 调试 ==========
# 进入 Pod 容器
kubectl exec -it <pod-name> -n smart-reserve -- sh

# 从 Pod 复制文件到本地
kubectl cp <pod-name>:/app/logs/app.log ./app.log -n smart-reserve

# 查看 Service 端点（关联哪些 Pod）
kubectl get endpoints ticket-service -n smart-reserve

# ========== 清理 ==========
# 删除全部资源
kubectl delete -f k8s/

# 删除命名空间（连带删除所有资源）
kubectl delete namespace smart-reserve
```

---

## 四、微服务在 K8s 中的访问方式

### 4.1 集群内服务间调用

```java
// 票务服务调用订单服务（通过 Service 名）
@FeignClient(name = "order-service", url = "http://order-service.smart-reserve.svc.cluster.local:8082")
public interface OrderClient {
    @PostMapping("/api/orders")
    OrderVO createOrder(@RequestBody OrderDTO dto);
}
```

**K8s DNS 解析：**
```
order-service.smart-reserve.svc.cluster.local
│             │         │    │
│             │         │    └── 集群域名后缀
│             │         └── Service 类型
│             └── 命名空间
└── Service 名称
```

### 4.2 外部访问微服务

```
用户浏览器
    │
    ▼
┌─────────────┐
│  Ingress    │  （L7 负载均衡，基于域名/路径路由）
│  Controller │
└──────┬──────┘
       │
       ▼
┌─────────────┐
│   Service   │  （ClusterIP，内部负载均衡）
│  (Gateway)  │
└──────┬──────┘
       │
       ▼
    Pod 列表
```

---

## 五、生产环境 checklist

| 检查项 | 说明 |
|--------|------|
| ✅ 资源限制 | 所有容器设置 requests 和 limits |
| ✅ 健康检查 | 配置 LivenessProbe 和 ReadinessProbe |
| ✅ 非 root 运行 | securityContext.runAsNonRoot: true |
| ✅ 配置分离 | 使用 ConfigMap 和 Secret |
| ✅ 自动扩缩容 | 配置 HPA |
| ✅ 日志收集 | 使用 EFK/PLG 集中收集日志 |
| ✅ 监控告警 | 部署 Prometheus + Grafana |
| ✅ 备份策略 | 数据库定期备份 |
| ✅ 网络策略 | NetworkPolicy 限制 Pod 间通信 |
| ✅ RBAC | 限制 ServiceAccount 权限 |
