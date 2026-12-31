package com.aiagent.core.model;

import java.time.Instant;

/**
 * temp_target_metadata 행: 현재 요청에서 관찰한 값
 *
 * @param sizeBytes 확인한 전체 용량. 보호 대상의 용량을 포함한다
 * @param protectedBytes sizeBytes 중 시스템 보호 대상의 용량
 * @param containsGuarded 하위에 시스템 보호 대상이나 보호 여부를 모르는 항목이 있으면 true
 * @param volumeId 관찰한 저장 장치의 식별값. 탐색이 끝날 때까지 같은 장치였음을 확인하지 못했으면 null
 */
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
        ChangeStatus changeStatus,
        long protectedBytes,
        boolean containsGuarded,
        String volumeId) {

    /** 정리 후보를 선별할 때 사용하는 용량. 시스템 보호 대상의 용량을 뺀다. 미확인이면 0이다. */
    public long candidateBytes() {
        return sizeBytes == null ? 0 : sizeBytes - protectedBytes;
    }

    /** 확인된 용량이 있고 전체를 합산한 값일 때만 true. 용량이 null이면 미확인이며 0과 다르다. */
    public boolean isSizeComplete() {
        return sizeBytes != null && coverageStatus == CoverageStatus.COMPLETE;
    }

    /** 보호 제외나 누락 때문에 일부만 합산한 용량이면 true. */
    public boolean isSizePartial() {
        return sizeBytes != null && coverageStatus != CoverageStatus.COMPLETE;
    }
}
