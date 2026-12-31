package com.aiagent.core.scan;

/**
 * 탐색 전체의 결과. 개별 항목은 탐색 중에 전달되며 여기에 모으지 않는다.
 *
 * @param root 탐색 시작 경로의 결과
 * @param cancelled 중단 요청으로 끝났으면 true
 * @param failureCount 접근 실패, 입출력 오류, 탐색 도중 사라짐으로 조회하지 못한 항목 수
 */
public record ScanSummary(
        ScannedEntry root,
        boolean cancelled,
        long fileCount,
        long directoryCount,
        long failureCount) {
}
