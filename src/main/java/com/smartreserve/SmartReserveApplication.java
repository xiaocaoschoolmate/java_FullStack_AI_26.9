package com.smartreserve;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * AI智能客服 + 高并发预约双核平台 —— 应用启动类
 */
@SpringBootApplication //自动装配
@MapperScan(basePackages = "com.smartreserve.mapper") //批量注册 Mapper 接口
@EnableTransactionManagement  //开启注解式事务
@EnableScheduling  //开启定时任务
@EnableAsync //开启异步方法
public class SmartReserveApplication {

    public static void main(String[] args) {
        SpringApplication.run(SmartReserveApplication.class, args);
    }
}
