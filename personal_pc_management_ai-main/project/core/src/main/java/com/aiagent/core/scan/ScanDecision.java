package com.aiagent.core.scan;

import com.aiagent.core.model.ProtectionStatus;

/**
 * 정책의 검사 결과. 뒤에 있는 값일수록 엄격하다.
 *
 * <p>PROTECTED는 용량을 조회하고, PROTECTED_EXCLUDE는 하위를 탐색하지 않으며, OUT_OF_SCOPE는 조회 자체를 하지 않는다.
 */
public enum ScanDecision {
    GENERAL(ProtectionStatus.GENERAL),
    UNKNOWN(ProtectionStatus.UNKNOWN),
    PROTECTED(ProtectionStatus.PROTECTED),
    PROTECTED_EXCLUDE(ProtectionStatus.PROTECTED),
    OUT_OF_SCOPE(ProtectionStatus.UNKNOWN);

    private final ProtectionStatus protectionStatus;

    ScanDecision(ProtectionStatus protectionStatus) {
        this.protectionStatus = protectionStatus;
    }

    public ProtectionStatus protectionStatus() {
        return protectionStatus;
    }

    ScanDecision stricter(ScanDecision other) {
        return compareTo(other) >= 0 ? this : other;
    }
}
