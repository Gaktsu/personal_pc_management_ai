package com.aiagent.core.model;

import java.time.Instant;

/** analysis_batch 행 */
public record AnalysisBatch(
        Long id,
        long requestId,
        BatchStage stage,
        int batchOrder,
        BatchStatus status,
        Instant startedAt,
        Instant endedAt,
        String failureReason) {
}
