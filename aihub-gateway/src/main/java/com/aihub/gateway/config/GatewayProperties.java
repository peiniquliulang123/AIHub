package com.aihub.gateway.config;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关配置（application.yml 中 aihub.gateway 前缀）。
 *
 * @param providers    供应商注册表：供应商 id -> 连接信息
 * @param modelRouting 模型路由表：模型名 -> 供应商 id
 * @param apiKeys      入站鉴权白名单；为空时表示开发模式（不鉴权）
 * @param rateLimit    入站限流（令牌桶，apiKey + model 维度）
 * @param fallbacks    供应商降级链：主供应商 id -> 备用链（含模型名映射，按顺序尝试）
 * @param usage        用量计量
 */
@ConfigurationProperties(prefix = "aihub.gateway")
public record GatewayProperties(
        Map<String, Provider> providers,
        Map<String, String> modelRouting,
        List<String> apiKeys,
        RateLimit rateLimit,
        Map<String, List<Fallback>> fallbacks,
        Usage usage) {

    /** 上游供应商连接信息 */
    public record Provider(String baseUrl, String apiKey) {
    }

    /** 降级目标：备用供应商 + 该供应商下实际使用的模型名（不同供应商模型名不通用） */
    public record Fallback(String provider, String model) {
    }

    /**
     * 限流配置。令牌桶容量 = qpm（允许一分钟内的突发），补充速率 = qpm / 60。
     * redis-url 配置后限流实现从内存切换为 Redis Lua（多实例共享配额）。
     */
    public record RateLimit(Boolean enabled, Integer defaultQpm, Map<String, Integer> modelQpm,
                            String redisUrl) {

        /** modelQpm 优先，其次 defaultQpm；都未配置返回 null（不限流） */
        public Integer qpmFor(String model) {
            if (modelQpm != null && modelQpm.containsKey(model)) {
                return modelQpm.get(model);
            }
            return defaultQpm;
        }
    }

    /** 用量计量：enabled=false 时为 no-op；path 为 JSONL 落盘路径 */
    public record Usage(Boolean enabled, String path) {
    }

    public Map<String, Provider> effectiveProviders() {
        return providers == null ? Map.of() : providers;
    }

    public Map<String, String> effectiveModelRouting() {
        return modelRouting == null ? Map.of() : modelRouting;
    }

    public List<String> effectiveApiKeys() {
        return apiKeys == null ? List.of()
                : apiKeys.stream().filter(k -> k != null && !k.isBlank()).toList();
    }

    public RateLimit effectiveRateLimit() {
        return rateLimit == null ? null : rateLimit;
    }

    public Map<String, List<Fallback>> effectiveFallbacks() {
        return fallbacks == null ? Map.of() : fallbacks;
    }

    public Usage effectiveUsage() {
        return usage == null ? new Usage(false, null) : usage;
    }
}
