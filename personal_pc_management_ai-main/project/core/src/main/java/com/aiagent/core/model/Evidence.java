package com.aiagent.core.model;

import java.time.Instant;

/** evidence 행: 확정 근거 */
public record Evidence(
        Long id,
        EvidenceType type,
        String source,
        String content,
        Long sourceTargetId,
        Long sourceProgramId,
        String contentHash,
        Instant collectedAt,
        EvidenceValidity validityStatus,
        Long sourceRelationshipId) {
}
