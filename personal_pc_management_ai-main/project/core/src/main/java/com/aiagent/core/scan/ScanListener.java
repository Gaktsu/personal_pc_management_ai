package com.aiagent.core.scan;

import java.nio.file.Path;

/** 탐색 결과를 받는 대상. 예외를 던지면 탐색이 중단된다. */
@FunctionalInterface
public interface ScanListener {

    /** 항목 하나를 받는다. 하위 항목이 상위 디렉토리보다 먼저 전달된다. */
    void onEntry(ScannedEntry entry);

    /**
     * 이미 전달한 하위 항목을 모두 버려야 할 때 호출된다. 디렉토리 자신의 항목은 이후에 전달된다.
     *
     * <p>디렉토리를 다시 조회하거나, 조회 중 링크로 바뀌어 하위 항목이 범위 밖의 정보일 수 있을 때이다.
     * 저장하는 구현은 반드시 재정의해 저장한 하위 항목도 지워야 한다.
     *
     * @param directory 하위 항목을 버릴 디렉토리
     */
    default void onDiscard(Path directory) {
    }
}
