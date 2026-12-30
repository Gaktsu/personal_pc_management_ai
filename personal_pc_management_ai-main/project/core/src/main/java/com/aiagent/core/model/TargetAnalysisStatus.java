package com.aiagent.core.model;

/**
 * 요청 대상의 분석 수행 상태.
 *
 * <p>묶음에 배정하지 않은 대상은 두 상태로 구분한다. PENDING은 최소 용량 미만이나 기존 판단 재사용처럼 분석이 필요 없어
 * 정상적으로 제외한 대상이고, NOT_ANALYZED는 분석이 필요했지만 한도나 실패로 분석하지 못한 대상이다.
 * NOT_ANALYZED가 남으면 요청은 일부 완료로 분류된다.
 */
public enum TargetAnalysisStatus {
    PENDING, ANALYZING, COMPLETED, PARTIALLY_MISSING, NOT_ANALYZED
}
