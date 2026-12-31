package com.aiagent.application.repository;

import java.util.Map;

import com.aiagent.core.model.BatchStage;

/**
 * 요청 하나에 적용할 호출 한도. 조회와 제출을 따로 정한다.
 *
 * @param invalidInputsPerBatch 묶음마다 허용하는 잘못된 입력 횟수. 조회, 제출, 허용되지 않는 외부 검색어를 따로 세며, 모두 사용하면
 *        그 종류의 도구만 차단한다
 * @param expansions 초기 범위 밖의 관련 경로를 조사할 수 있는 횟수. 0이면 범위를 확장하지 않는다
 */
public record RequestLimits(Calls query, Calls submit, long invalidInputsPerBatch, long expansions) {

    /** 실측 전의 임시 값이다. 실제 사용량을 측정한 뒤 조정해야 한다. */
    public static final RequestLimits DEFAULT = new RequestLimits(
            new Calls(600, Map.of(BatchStage.BATCH_ANALYSIS, 400L, BatchStage.GROUPING, 100L, BatchStage.REANALYSIS, 100L),
                    60, 15),
            new Calls(400, Map.of(BatchStage.BATCH_ANALYSIS, 240L, BatchStage.GROUPING, 100L, BatchStage.REANALYSIS, 60L),
                    60, 5),
            10, 50);

    /**
     * 도구 호출 횟수의 한도
     *
     * @param perStage 단계별 한도. 합이 요청 전체의 한도를 넘을 수 없으므로 앞 단계가 뒤 단계의 몫을 사용하지 못한다
     */
    public record Calls(long perRequest, Map<BatchStage, Long> perStage, long perBatch, long perTarget) {

        public Calls {
            perStage = Map.copyOf(perStage);
            if (perStage.size() != BatchStage.values().length
                    || perStage.values().stream().mapToLong(Long::longValue).sum() > perRequest) {
                throw new IllegalArgumentException("모든 단계의 한도가 필요하며, 합이 요청 전체의 한도를 넘을 수 없습니다.");
            }
        }
    }
}
