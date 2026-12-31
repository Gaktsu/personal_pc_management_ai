package com.aiagent.core.scan;

/**
 * 항목을 정상적으로 조회하지 못한 이유.
 *
 * <p>NOT_FOUND는 조회 시점에 경로가 없었다는 관찰이며 그 자체로 삭제 확정이 아니다.
 * REPLACED는 탐색 중 디렉토리가 링크 등으로 바뀐 것이고, UNSUPPORTED_NAME은 일반 경로로 조회할 수 없는 이름이다.
 */
public enum ScanIssue {
    NOT_FOUND, ACCESS_DENIED, IO_ERROR, OUT_OF_SCOPE, REPLACED, UNSUPPORTED_NAME
}
