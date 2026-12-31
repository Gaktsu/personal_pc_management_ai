package com.aiagent.application.collection;

import java.util.List;
import java.util.Map;

import com.aiagent.core.model.ProgramChangeStatus;
import com.aiagent.core.model.ProgramSource;
import com.aiagent.core.program.InstalledProgramScan.SourceStatus;

/**
 * 설치 프로그램 조회 결과. 프로그램별 정보는 요청의 임시 저장소에 있다.
 *
 * @param cancelled 취소 요청된 요청이어서 기록하지 않았으면 true
 * @param sources 출처별 조회 결과. 실패한 출처가 있으면 목록이 불완전하다
 * @param changes 변경 상태별 프로그램 ID
 */
public record ProgramCollectionResult(boolean cancelled, Map<ProgramSource, SourceStatus> sources,
        Map<ProgramChangeStatus, List<Long>> changes) {
}
