package com.aiagent.application.collection;

/** 초기 분석 대상 선별에서 대상마다 내린 결정과 이유 */
public enum TargetSelection {
    /** 분석: 확정 판단이 없는 대상 */
    ANALYZE_NEW(Outcome.SELECTED),
    /** 재분석: 변경, 관련 근거나 그룹의 변경, 또는 유효성 미확인으로 기존 판단을 재사용할 수 없음 */
    REANALYZE(Outcome.SELECTED),
    /** 정상 제외: 변경이 없고 근거가 모두 유효해 기존 판단을 재사용함 */
    REUSED(Outcome.EXCLUDED),
    /** 정상 제외: 시스템 보호 대상을 뺀 용량이 최소 용량 미만 */
    BELOW_MINIMUM(Outcome.EXCLUDED),
    /** 정상 제외: 시스템 보호 대상 */
    PROTECTED(Outcome.EXCLUDED),
    /** 정상 제외: 상위 디렉토리를 분석하거나 재사용하므로 따로 분석하지 않음 */
    COVERED_BY_PARENT(Outcome.EXCLUDED),
    /** 정상 제외: 여러 프로그램이나 사용자의 데이터를 담는 상위 폴더여서 하위 디렉토리를 대신 분석함 */
    CONTAINER(Outcome.EXCLUDED),
    /** 정상 제외: 시스템 보호 대상이나 보호 여부를 모르는 항목을 포함한 폴더여서 안전한 하위 디렉토리를 대신 분석함 */
    CONTAINS_GUARDED(Outcome.EXCLUDED),
    /** 정상 제외: 삭제 확인 */
    DELETED(Outcome.EXCLUDED),
    /** 미분석: 완전하게 관찰하지 못해 이번 결과를 확정할 수 없음 */
    NOT_OBSERVED(Outcome.NOT_ANALYZED),
    /** 미분석: 확정할 때와 같은 저장 장치인지 확인하지 못해 이번 결과를 확정할 수 없음 */
    VOLUME_UNVERIFIED(Outcome.NOT_ANALYZED);

    enum Outcome {
        SELECTED, EXCLUDED, NOT_ANALYZED
    }

    private final Outcome outcome;

    TargetSelection(Outcome outcome) {
        this.outcome = outcome;
    }

    Outcome outcome() {
        return outcome;
    }
}
