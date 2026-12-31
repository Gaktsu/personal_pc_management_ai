package com.aiagent.core.scan;

import java.nio.file.Path;

/**
 * 경로 하나를 직접 조회한 결과.
 *
 * @param path 존재하면 실제 이름(대소문자 포함)의 경로, 아니면 조회한 경로
 * @param type 존재하면 유형, 아니면 UNKNOWN
 * @param issue 조회하지 못한 이유. NOT_FOUND는 링크가 아닌 상위 디렉토리에 접근할 수 있는 상태에서 확인한 부재이다
 */
public record PathProbe(Path path, ScanEntryType type, ScanIssue issue) {
}
