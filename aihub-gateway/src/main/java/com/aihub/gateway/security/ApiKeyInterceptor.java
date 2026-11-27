package com.aihub.gateway.security;

import java.io.IOException;

import com.aihub.gateway.config.GatewayProperties;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 入站鉴权：校验 Authorization: Bearer &lt;key&gt; 是否在白名单内。
 *
 * <p>错误响应沿用 OpenAI 错误协议，调用方无需特殊处理。
 * <p>白名单为空 = 开发模式，放行所有请求（生产必须配置 AIHUB_API_KEY）。
 */
@Component
public class ApiKeyInterceptor implements HandlerInterceptor {

    private final GatewayProperties properties;

    public ApiKeyInterceptor(GatewayProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        var allowed = properties.effectiveApiKeys();
        if (allowed.isEmpty()) {
            return true; // 开发模式
        }
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            String key = auth.substring("Bearer ".length()).trim();
            if (allowed.contains(key)) {
                return true;
            }
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(
                "{\"error\":{\"message\":\"invalid api key\",\"type\":\"invalid_request_error\","
                        + "\"code\":\"invalid_api_key\"}}");
        return false;
    }
}
