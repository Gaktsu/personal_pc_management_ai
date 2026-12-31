package com.aiagent.core.model;

/**
 * 초기 탐색의 진행 상태.
 *
 * <p>일부 항목을 조회하지 못했어도 탐색을 끝까지 마쳤으면 COMPLETED이고, 예외로 중단되면 FAILED이다.
 * 프로그램이 종료되어 실패를 기록하지 못한 탐색은 RUNNING으로 남는다.
 */
public enum CollectionStatus {
    NOT_STARTED, RUNNING, COMPLETED, FAILED
}
