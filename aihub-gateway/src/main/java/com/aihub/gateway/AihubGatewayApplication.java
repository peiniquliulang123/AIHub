package com.aihub.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * AIHub 模型网关。
 *
 * <p>W1 能力：OpenAI 兼容协议入站、按 model 路由到供应商、SSE 流式透传、入站 API Key 鉴权。
 *
 * <p>设计原则：网关是协议级转发层，不引入任何模型 SDK——只搬运字节与事件，
 * 上游供应商对调用方完全透明。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AihubGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(AihubGatewayApplication.class, args);
    }
}
