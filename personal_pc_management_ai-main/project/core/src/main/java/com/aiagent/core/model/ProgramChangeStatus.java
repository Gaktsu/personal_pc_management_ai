package com.aiagent.core.model;

/**
 * 이전 확정 설치 정보와 비교한 결과.
 *
 * <p>REMOVAL_SUSPECTED는 등록되어 있던 모든 출처를 조회했지만 목록에 없다는 뜻이며, 제거를 확정한 것이 아니다.
 * 출처를 조회하지 못했거나 등록 위치를 모르면 UNKNOWN이다.
 */
public enum ProgramChangeStatus {
    NEW_OBSERVATION, CHANGED, UNCHANGED, REMOVAL_SUSPECTED, UNKNOWN
}
