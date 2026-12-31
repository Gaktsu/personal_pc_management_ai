package com.aiagent.core.scan;

import java.nio.file.Path;

/** 탐색 범위와 보호 정책을 적용하는 검사 지점 */
@FunctionalInterface
public interface ScanPolicy {

    /**
     * 항목의 메타데이터를 읽거나 하위를 열기 전에 호출된다.
     *
     * <p>시작 경로는 두 번 검사한다. 먼저 지정된 경로 그대로, 다음으로 링크를 해석한 실제 경로로 검사하고
     * 더 엄격한 결과를 적용한다. 하위 항목은 실제 경로로만 검사한다.
     *
     * @param path 정규화된 절대 경로
     * @return 검사 결과. 예외를 던지면 탐색 전체가 중단된다
     */
    ScanDecision inspect(Path path);
}
