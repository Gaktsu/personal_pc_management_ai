package com.aiagent.core.scan;

/**
 * 재조회와 지문 메모리의 상한.
 *
 * @param retriesPerDirectory 디렉토리 하나를 다시 조회하는 최대 횟수
 * @param retriesPerScan 탐색 전체의 최대 재조회 횟수. 중첩된 디렉토리의 재조회가 곱으로 늘어나는 것을 막는다
 * @param retryEntryLimit 하위 항목이 이보다 많은 디렉토리는 다시 조회하지 않는다
 * @param fingerprintEntries 지문 계산을 위해 동시에 보관하는 최대 항목 수. 항목마다 약 60바이트를 사용한다
 */
record ScanLimits(int retriesPerDirectory, int retriesPerScan, int retryEntryLimit, int fingerprintEntries) {

    static final ScanLimits DEFAULT = new ScanLimits(2, 100, 10_000, 1_000_000);
}
