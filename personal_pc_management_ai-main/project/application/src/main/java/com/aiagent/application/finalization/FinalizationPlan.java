package com.aiagent.application.finalization;

import java.util.List;
import java.util.Map;

import com.aiagent.application.repository.ProgramMember;
import com.aiagent.core.model.AnalysisResult;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.ProgramTarget;
import com.aiagent.core.model.ProgramTargetRole;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.ResultValidity;
import com.aiagent.core.model.TargetMetadata;
import com.aiagent.core.model.TempEvidence;

/**
 * 확정 트랜잭션에서 수행할 변경 목록과 표시용 결과.
 *
 * <p>모든 값이 record와 컬렉션이므로, 트랜잭션 안에서 다시 만든 계획과 equals로 비교해 그 사이의 변경을 찾는다.
 *
 * @param retiredRootIds          삭제가 확인된 최상위 대상 ID
 * @param retiredTargetIds        함께 삭제할 하위 대상을 포함한 전체 대상 ID
 * @param promotedTargetIds       승격할 임시 대상 ID(필요한 조상 포함)
 * @param parentLinks             부모가 비어 있는 대상에 새로 연결할 부모. 키는 대상 ID, 값은 부모 ID
 * @param changedEvidenceIds      출처가 변경되거나 삭제된 확정 근거 ID
 * @param reviewRelationshipIds   근거가 변경되어 재검토가 필요한 확정 관계 ID
 * @param deletedRelationshipIds  참여 대상이 삭제되어 제거할 확정 관계 ID
 * @param evidence                확정할 임시 근거. 키는 임시 근거 ID
 * @param relationships           확정할 임시 관계. 키는 임시 관계 ID
 * @param resultValidity          내용은 유지하고 유효성만 변경할 기존 판단. 키는 대상 ID
 * @param reviewMembers           재검토로 표시할 기존 그룹 구성원
 * @param removedMembers          제거할 기존 그룹 구성원
 * @param view                    저장에 성공했을 때의 표시용 결과
 * @param unsavedView             저장에 실패해 이전 정보를 유지했을 때의 표시용 결과
 */
public record FinalizationPlan(
        long requestId,
        List<Long> retiredRootIds,
        List<Long> retiredTargetIds,
        List<Long> promotedTargetIds,
        Map<Long, Long> parentLinks,
        List<Long> promotedProgramIds,
        List<TargetMetadata> targetMetadata,
        List<ProgramMetadata> programMetadata,
        List<Long> changedEvidenceIds,
        List<Long> reviewRelationshipIds,
        List<Long> deletedRelationshipIds,
        Map<Long, TempEvidence> evidence,
        Map<Long, RelationshipPlan> relationships,
        List<ResultPlan> results,
        List<Revalidation> revalidations,
        Map<Long, ResultValidity> resultValidity,
        List<MemberPlan> members,
        List<ProgramMember> reviewMembers,
        List<ProgramMember> removedMembers,
        RequestResultView view,
        RequestResultView unsavedView) {

    /** 확정할 관계와 참여 대상, 근거 */
    public record RelationshipPlan(String key, String type, String reasoning, List<RelationshipMember> members,
            List<EvidenceRef> evidence) {
    }

    /** 확정할 판단과 근거 */
    public record ResultPlan(AnalysisResult result, List<EvidenceRef> evidence) {
    }

    /** 재분석 없이 유효함을 확인한 기존 판단. 현재 관찰값의 지문으로 마지막 검토 정보만 갱신한다. */
    public record Revalidation(long targetId, String metadataHash, String directHash, String coverageHash,
            Long reclaimableBytes) {
    }

    /** 추가하거나 갱신할 그룹 구성원 */
    public record MemberPlan(ProgramTarget member, List<ProgramTargetRole> roles, List<EvidenceRef> evidence) {
    }
}
