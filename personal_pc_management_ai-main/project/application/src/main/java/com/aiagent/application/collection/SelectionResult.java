package com.aiagent.application.collection;

import java.util.List;
import java.util.Map;

/**
 * 분석 대상 선별 결과.
 *
 * @param cancelled 취소 요청된 요청이어서 선별하지 않았으면 true
 * @param selected 분석할 대상 ID. 용량이 큰 순서
 * @param decisions 요청의 모든 대상 ID별 결정
 */
public record SelectionResult(boolean cancelled, List<Long> selected, Map<Long, TargetSelection> decisions) {
}
