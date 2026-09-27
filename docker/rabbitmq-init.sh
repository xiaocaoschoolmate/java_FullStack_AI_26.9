#!/bin/bash
# =====================================================================================
#  RabbitMQ 容器首次启动时执行的初始化脚本
# =====================================================================================
#  职责：
#    创建应用所需的 virtual-host（逻辑隔离单元）并授权给 admin 用户。
#
#  知识点：
#    1. RabbitMQ 官方镜像支持的环境变量只有 RABBITMQ_DEFAULT_USER / PASS / VHOST，
#       但 RABBITMQ_DEFAULT_VHOST 在多 vhost 场景下不够用，且不会自动授权。
#       用 /docker-entrypoint-initdb.d 下的脚本可以精确控制。
#    2. vhost 与用户的关系是「授权」而非「创建」：
#       用户全局存在，需要单独授予某个 vhost 的 configure/write/read 权限。
#    3. 该脚本只在「数据卷为空」的首次启动时执行一次。
#       若需重新执行：docker compose down -v && docker compose up -d
# =====================================================================================

set -e

echo ">>> [init] 开始初始化 RabbitMQ vhost 与权限"

# 等待 RabbitMQ 服务真正就绪（后台启动需要时间）
for i in $(seq 1 30); do
    if rabbitmqctl status >/dev/null 2>&1; then
        echo ">>> [init] RabbitMQ 已就绪"
        break
    fi
    echo ">>> [init] 等待 RabbitMQ 启动... ($i/30)"
    sleep 2
done

# 创建应用使用的虚拟主机（已存在则忽略报错）
rabbitmqctl add_vhost /smart-reserve 2>/dev/null || echo ">>> [init] vhost /smart-reserve 已存在"

# 授予 admin 用户对该 vhost 的全部权限
# 三个权限位含义：
#   configure —— 可创建/删除该 vhost 下的队列、交换机
#   write     —— 可向该 vhost 发布消息
#   read      —— 可从该 vhost 消费消息
rabbitmqctl set_permissions -p /smart-reserve admin ".*" ".*" ".*"

# 开启 RabbitMQ 管理插件（镜像已内置，幂等操作）
rabbitmq-plugins enable rabbitmq_management 2>/dev/null || true

echo ">>> [init] 初始化完成"
echo ">>> [init] 管理台地址：http://localhost:15672  （账号 admin / admin123456）"
echo ">>> [init] 虚拟主机：/smart-reserve"
