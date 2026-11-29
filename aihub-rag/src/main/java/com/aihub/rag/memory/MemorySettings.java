package com.aihub.rag.memory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounds the per-conversation memory working set and each maintenance call. */
@Component
public record MemorySettings(
        @Value("${aihub.memory.recent-turns:6}") int recentTurns,
        @Value("${aihub.memory.max-facts:200}") int maxFacts,
        @Value("${aihub.memory.recall-top-k:4}") int recallTopK,
        @Value("${aihub.memory.recall-min-similarity:0.65}") double recallMinSimilarity,
        @Value("${aihub.memory.maintenance-input-tokens:6000}") int maintenanceInputTokens,
        @Value("${aihub.memory.summary-tokens:1200}") int summaryTokens,
        @Value("${aihub.memory.timeout-seconds:20}") int timeoutSeconds,
        @Value("${aihub.memory.max-facts-per-maintenance:8}") int maxFactsPerMaintenance) {

    public MemorySettings {
        if (recentTurns < 1 || recentTurns > 50 || maxFacts < 1 || maxFacts > 2000
                || recallTopK < 1 || recallTopK > maxFacts || recallMinSimilarity < 0
                || recallMinSimilarity > 1 || summaryTokens < 128
                || maintenanceInputTokens < summaryTokens + 2200
                || timeoutSeconds < 1 || timeoutSeconds > 120
                || maxFactsPerMaintenance < 1 || maxFactsPerMaintenance > 10) {
            throw new IllegalArgumentException("Invalid aihub.memory limits");
        }
    }

    public static MemorySettings defaults() {
        return new MemorySettings(6, 200, 4, 0.65, 6000, 1200, 20, 8);
    }
}
