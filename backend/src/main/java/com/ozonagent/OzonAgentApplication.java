package com.ozonagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class OzonAgentApplication {
    /**
     * 启动商品套图工作台的后端服务。
     *
     * @param args 传递给 Spring Boot 的命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(OzonAgentApplication.class, args);
    }
}
