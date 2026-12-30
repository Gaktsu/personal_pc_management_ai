package com.aiagent.core.model;

import java.time.Instant;

/**
 * temp_evidence 행
 *
 * @param contentHash        근거 내용 자체의 지문. 출처 대상의 변경 여부는 이 값으로 판단하지 않는다
 * @param sourceMetadataHash 근거를 수집할 때 확인한 출처 대상의 전체 하위 지문. 알 수 없으면 null
 * @param sourceDirectHash   근거를 수집할 때 확인한 출처 대상의 직속 항목 지문
 * @param sourceCoverageHash 근거를 수집할 때 확인한 출처 대상의 관찰 범위 지문
 * @param validityStatus     출처인 임시 관계가 바뀌면 CHANGED
 */
public record TempEvidence(
        Long id,
        long requestId,
        EvidenceType type,
        String source,
        String content,
        Long sourceProgramId,
        String contentHash,
        Instant collectedAt,
        Long sourceTargetId,
        Long sourceRelationshipId,
        Long sourceTempRelationshipId,
        String sourceMetadataHash,
        String sourceDirectHash,
        String sourceCoverageHash,
        EvidenceValidity validityStatus) {
}
