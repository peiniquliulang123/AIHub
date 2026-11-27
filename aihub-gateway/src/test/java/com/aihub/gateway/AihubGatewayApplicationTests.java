package com.aihub.gateway;

import org.junit.jupiter.api.Test;

import org.springframework.boot.test.context.SpringBootTest;

/**
 * 上下文加载冒烟测试：不依赖外部 API Key，保证 CI 基本可编译可启动。
 */
@SpringBootTest
class AihubGatewayApplicationTests {

    @Test
    void contextLoads() {
    }
}
