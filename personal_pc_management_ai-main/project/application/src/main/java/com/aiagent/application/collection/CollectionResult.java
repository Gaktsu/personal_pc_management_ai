package com.aiagent.application.collection;

import com.aiagent.core.scan.ScanIssue;

/**
 * 초기 탐색의 결과. 대상별 결과는 요청의 임시 저장소에 있다.
 *
 * @param cancelled 취소 요청으로 끝났으면 true. 호출자가 FinalizationService.cancel로 요청을 종료해야 한다
 * @param rootIssue 시작 경로 자체를 조회하지 못한 이유. 조회했으면 null
 * @param failureCount 조회하지 못한 항목 수
 */
public record CollectionResult(boolean cancelled, ScanIssue rootIssue, long fileCount, long directoryCount,
        long failureCount) {
}
