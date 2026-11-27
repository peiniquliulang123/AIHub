package com.aihub.rag.security;

import java.io.IOException;

import com.aihub.rag.config.RagProperties;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 入站鉴权：校验 Authorization: Bearer &lt;key&gt; 是否在白名单内（留空 = 开发模式）。
 */
@Component
public class ApiKeyInterceptor implements HandlerInterceptor {

    private final RagProperties properties;

    public ApiKeyInterceptor(RagProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        var allowed = properties.effectiveApiKeys();
        if (allowed.isEmpty()) {
            return true;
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
        response.getWriter().write("{\"error\":{\"message\":\"invalid api key\",\"code\":\"invalid_api_key\"}}");
        return false;
    }
}
