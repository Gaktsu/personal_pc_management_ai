package com.aiagent.application.finalization;

import java.util.Set;

import com.aiagent.application.repository.ProgramMember;

/**
 * DB에 저장된 정보만으로 알 수 없어 호출자가 전달하는 확인 결과.
 * 확인하지 않은 항목은 비워 두면 기존 데이터를 유지하거나 재검토로 표시한다.
 *
 * @param limitReached        전체 분석 한도에 도달해 종료했으면 true
 * @param unaffectedTargetIds 하위 변경이 기존 판단에 영향이 없음을 확인한 대상 ID (설계 5.5)
 * @param absentMembers       이번 검토에서 프로그램과의 관계가 없음을 확인한 기존 구성원 (설계 5.6)
 */
public record FinalizationInput(boolean limitReached, Set<Long> unaffectedTargetIds, Set<ProgramMember> absentMembers) {

    /** 추가로 확인한 내용이 없는 기본 입력 */
    public static final FinalizationInput NONE = new FinalizationInput(false, Set.of(), Set.of());
}
