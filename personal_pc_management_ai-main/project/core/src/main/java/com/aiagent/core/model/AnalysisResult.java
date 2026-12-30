package com.aiagent.core.model;

import java.time.Instant;

/** analysis_result 행: 대상별 최신 확정 판단 */
public record AnalysisResult(
        Long id,
        long targetId,
        String purpose,
        DecisionStatus decisionStatus,
        String confirmedFacts,
        String inference,
        String analysisScope,
        Instant analyzedAt,
        String analyzedMetadataHash,
        String analyzedDirectHash,
        String analyzedCoverageHash,
        ResultValidity validityStatus,
        String lastValidatedMetadataHash,
        String lastValidatedDirectHash,
        String lastValidatedCoverageHash,
        Instant lastValidatedAt,
        Long estimatedReclaimableBytes) {
}
