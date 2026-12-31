package com.aiagent.core.model;

import java.time.Instant;

/**
 * temp_program_source 행: 설치 목록 출처 하나의 조회 결과
 *
 * @param scanStatus SUCCESS, PARTIAL_SUCCESS(일부 항목을 읽지 못함), FAILED(목록 자체를 읽지 못함) 중 하나
 * @param failureCode 실패 원인 코드. 경로나 프로그램 이름은 담지 않는다. 실패가 없으면 null
 * @param programCount 이 출처에서 읽은 프로그램 수
 */
public record ProgramSourceResult(
        long requestId,
        ProgramSource source,
        ScanStatus scanStatus,
        String failureCode,
        int programCount,
        Instant collectedAt) {
}
