package com.aiagent.application.finalization;

/** 이번 분석 결과를 확정하지 않은 이유 */
public enum ExclusionReason {
    /** 재검토 필요로 표시되었거나 재분석이 끝나지 않음 */
    REVIEW_REQUIRED,
    /** 대상 분석이 완료되지 않음 */
    ANALYSIS_INCOMPLETE,
    /** 탐색 실패, 누락 또는 그 영향으로 현재 관찰값을 확정할 수 없음 */
    OBSERVATION_INCOMPLETE,
    /** 같은 경로의 기존 대상이 남아 있어 새 대상을 확정할 수 없음 */
    PATH_CONFLICT,
    /** 필수 항목이 비어 있음 */
    INVALID_CONTENT,
    /** 시스템 보호 대상이거나, 보호 여부가 불확실한데 정리 가능으로 판단함 */
    PROTECTION_POLICY,
    /** 분석 이후 대상이 변경되었거나 지문을 확인할 수 없음 */
    FINGERPRINT_MISMATCH,
    /** 근거가 없거나 현재 유효한지 확인할 수 없음 */
    EVIDENCE_INVALID,
    /** 기존 근거를 재확인하지 못한 보류 판단이므로 이전 판단을 유지함 */
    PREVIOUS_KEPT
}
