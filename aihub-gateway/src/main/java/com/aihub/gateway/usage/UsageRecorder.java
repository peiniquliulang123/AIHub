package com.aihub.gateway.usage;

/**
 * 用量计量抽象。当前实现：JSONL 异步落盘；
 * 部署阶段接入 ClickHouse 后仅新增一个 sink 实现，调用方零改动。
 */
public interface UsageRecorder {

    void record(UsageEvent event);
}
