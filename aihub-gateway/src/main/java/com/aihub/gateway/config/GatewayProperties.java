package com.aihub.gateway.config;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关配置（application.yml 中 aihub.gateway 前缀）。
 *
 * @param providers     供应商注册表：供应商 id -> 连接信息
 * @param modelRouting  模型路由表：模型名 -> 供应商 id
 * @param apiKeys       入站鉴权白名单；为空时表示开发模式（不鉴权）
 */
@ConfigurationProperties(prefix = "aihub.gateway")
public record GatewayProperties(
        Map<String, Provider> providers,
        Map<String, String> modelRouting,
        List<String> apiKeys) {

    /** 上游供应商连接信息 */
    public record Provider(String baseUrl, String apiKey) {
    }

    /** 归一化后的供应商注册表（容忍 YAML 缺字段） */
    public Map<String, Provider> effectiveProviders() {
        return providers == null ? Map.of() : providers;
    }

    /** 归一化后的模型路由表 */
    public Map<String, String> effectiveModelRouting() {
        return modelRouting == null ? Map.of() : modelRouting;
    }

    /** 归一化后的鉴权白名单：剔除空白项；为空即开发模式 */
    public List<String> effectiveApiKeys() {
        return apiKeys == null ? List.of()
                : apiKeys.stream().filter(k -> k != null && !k.isBlank()).toList();
    }
}
