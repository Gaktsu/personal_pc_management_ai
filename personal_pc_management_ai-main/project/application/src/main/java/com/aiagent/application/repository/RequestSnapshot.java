package com.aiagent.application.repository;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.AnalysisResult;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.GroupingReportTarget;
import com.aiagent.core.model.Program;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProgramTarget;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.RequestTarget;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetMetadata;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TempAnalysisResult;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.model.TempGroup;
import com.aiagent.core.model.TempGroupMember;
import com.aiagent.core.model.TempGroupingReport;
import com.aiagent.core.model.TempRelationship;

/**
 * 한 요청의 임시 데이터와, 그 요청의 대상에 대한 기존 확정 데이터를 한 시점에 읽은 값.
 *
 * <p>Map의 키는 별도 설명이 없으면 해당 행의 ID이다.
 *
 * @param targets          요청에 허용된 대상과 요청이 등록한 임시 대상
 * @param requestTargets   대상 ID별 허용 정보
 * @param observations     대상 ID별 현재 관찰값
 * @param batchTargetIds   분석 또는 재분석 묶음에 배정된 대상 ID. 그룹화 묶음은 제외한다
 * @param programs         요청과 관련된 프로그램
 * @param results          대상 ID별 임시 분석 결과
 * @param report           현재 그룹화 세대의 완료 보고. 없으면 null
 * @param metadata         대상 ID별 기존 확정 메타데이터
 * @param previousResults  대상 ID별 기존 확정 판단
 * @param previousMembers  요청 대상이 속한 기존 확정 그룹 연결
 */
public record RequestSnapshot(
        AnalysisRequest request,
        Map<Long, Target> targets,
        Map<Long, RequestTarget> requestTargets,
        Map<Long, TargetObservation> observations,
        Set<Long> batchTargetIds,
        Map<Long, Program> programs,
        List<ProgramObservation> programObservations,
        Map<Long, TempAnalysisResult> results,
        Map<Long, List<EvidenceRef>> resultEvidence,
        Map<Long, TempEvidence> evidence,
        Map<Long, TempRelationship> relationships,
        Map<Long, List<RelationshipMember>> relationshipMembers,
        Map<Long, List<EvidenceRef>> relationshipEvidence,
        Map<Long, TempGroup> groups,
        Map<Long, List<TempGroupMember>> groupMembers,
        Map<Long, List<EvidenceRef>> groupEvidence,
        TempGroupingReport report,
        List<GroupingReportTarget> reportTargets,
        List<Long> reportGroupIds,
        Map<Long, TargetMetadata> metadata,
        Map<Long, AnalysisResult> previousResults,
        List<ProgramTarget> previousMembers) {
}
