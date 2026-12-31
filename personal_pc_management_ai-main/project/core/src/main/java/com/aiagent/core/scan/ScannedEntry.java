package com.aiagent.core.scan;

import java.nio.file.Path;
import java.time.Instant;

import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;

/**
 * 탐색한 항목 하나의 메타데이터. path는 내부 전용이며 외부로 제공할 때는 마스킹해야 한다.
 *
 * @param sizeBytes 논리적 용량. 디렉토리는 확인한 전체 하위 파일의 합계이며, 미확인이면 null(0과 다르다)
 * @param excludedProtectedCount 자신을 포함해 제외되거나 접근하지 못한 보호 대상 수
 * @param issue 조회하지 못한 이유. 문제가 없거나 하위 항목에만 문제가 있으면 null
 * @param fingerprint 메타데이터 지문. 하위에 예상 밖 누락이 있거나 항목 자체를 끝까지 조회하지 못했으면 null
 * @param protectedBytes sizeBytes 중 시스템 보호 대상의 용량. 보호 대상 자신이면 sizeBytes와 같다
 * @param containsGuarded 하위에 시스템 보호 대상이나 보호 여부를 모르는 항목이 있으면 true
 */
public record ScannedEntry(
        Path path,
        ScanEntryType type,
        Long sizeBytes,
        Instant modifiedAt,
        Instant collectedAt,
        ProtectionStatus protectionStatus,
        ScanStatus scanStatus,
        CoverageStatus coverageStatus,
        int excludedProtectedCount,
        ScanIssue issue,
        Fingerprint fingerprint,
        long protectedBytes,
        boolean containsGuarded) {

    public ScannedEntry {
        if (protectionStatus == ProtectionStatus.PROTECTED) {
            protectedBytes = sizeBytes == null ? 0 : sizeBytes;
        }
    }

    /** 하위 항목이 없는 결과 */
    public ScannedEntry(Path path, ScanEntryType type, Long sizeBytes, Instant modifiedAt, Instant collectedAt,
            ProtectionStatus protectionStatus, ScanStatus scanStatus, CoverageStatus coverageStatus,
            int excludedProtectedCount, ScanIssue issue, Fingerprint fingerprint) {
        this(path, type, sizeBytes, modifiedAt, collectedAt, protectionStatus, scanStatus, coverageStatus,
                excludedProtectedCount, issue, fingerprint, 0, false);
    }

    /** 확인된 용량이 있고 전체를 합산한 값일 때만 true. */
    public boolean isSizeComplete() {
        return sizeBytes != null && coverageStatus == CoverageStatus.COMPLETE;
    }

    /**
     * 시작 경로로 직접 조회해 부재를 확인했을 때만 true. 탐색 도중 사라진 항목은 이름 변경이나 교체일 수 있어 false이다.
     * 삭제로 확정하려면 해당 경로를 시작 경로로 다시 탐색해야 한다.
     */
    public boolean isAbsenceConfirmed() {
        return issue == ScanIssue.NOT_FOUND && coverageStatus == CoverageStatus.COMPLETE;
    }
}
