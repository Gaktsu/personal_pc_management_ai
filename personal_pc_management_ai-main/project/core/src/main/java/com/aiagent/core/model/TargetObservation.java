package com.aiagent.core.model;

import java.time.Instant;

/** temp_target_metadata 행: 현재 요청에서 관찰한 값 */
public record TargetObservation(
        long requestId,
        long targetId,
        Instant modifiedAt,
        ProtectionStatus protectionStatus,
        Instant collectedAt,
        CoverageStatus coverageStatus,
        int excludedProtectedCount,
        String coverageHash,
        String metadataHash,
        Long sizeBytes,
        String directMetadataHash,
        ScanStatus scanStatus,
        ChangeStatus changeStatus) {

    /** 확인된 용량이 있고 전체를 합산한 값일 때만 true. 용량이 null이면 미확인이며 0과 다르다. */
    public boolean isSizeComplete() {
        return sizeBytes != null && coverageStatus == CoverageStatus.COMPLETE;
    }

    /** 보호 제외나 누락 때문에 일부만 합산한 용량이면 true. */
    public boolean isSizePartial() {
        return sizeBytes != null && coverageStatus != CoverageStatus.COMPLETE;
    }
}
