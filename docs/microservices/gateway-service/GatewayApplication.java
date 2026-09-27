package com.smartreserve.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 网关服务启动类
 *
 * 知识点：
 *   - @EnableDiscoveryClient 表示此服务会注册到 Nacos 注册中心
 *   - Gateway 本身也是一个微服务，需要被其他服务发现（如 Prometheus 监控）
 *   - 但外部流量统一走 Gateway，后端服务不直接暴露端口
 */
@SpringBootApplication
@EnableDiscoveryClient
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
