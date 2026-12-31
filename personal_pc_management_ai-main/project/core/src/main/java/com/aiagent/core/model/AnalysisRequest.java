package com.aiagent.core.model;

import java.time.Instant;

/**
 * analysis_request 행
 *
 * @param endType 요청을 종료한 처리. 진행 중이면 null
 * @param collectionStatus 초기 탐색의 진행 상태
 */
public record AnalysisRequest(
        Long id,
        String rootPath,
        long minSizeBytes,
        RequestStatus status,
        Instant startedAt,
        String settings,
        int groupingRevision,
        int regroupCount,
        Instant cancelRequestedAt,
        EndType endType,
        CollectionStatus collectionStatus) {

    /** 종료되었거나 취소 요청된 요청에는 새 데이터를 기록할 수 없다. */
    public boolean isOpen() {
        return status != RequestStatus.ENDED && cancelRequestedAt == null;
    }
}
