package com.aiagent.core.model;

import java.time.Instant;

/** temp_analysis_result 행 */
public record TempAnalysisResult(
        Long id,
        long requestId,
        long batchId,
        long targetId,
        String submissionId,
        String purpose,
        DecisionStatus decisionStatus,
        String confirmedFacts,
        String inference,
        String analysisScope,
        Instant analyzedAt,
        ResultReviewStatus reviewStatus,
        String analyzedMetadataHash,
        String analyzedDirectHash,
        String analyzedCoverageHash,
        Long estimatedReclaimableBytes) {
}
