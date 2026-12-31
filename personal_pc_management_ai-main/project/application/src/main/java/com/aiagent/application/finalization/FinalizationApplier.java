package com.aiagent.application.finalization;

import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aiagent.application.finalization.FinalizationPlan.RelationshipPlan;
import com.aiagent.application.repository.ConfirmedEvidenceRepository;
import com.aiagent.application.repository.ConfirmedGroupRepository;
import com.aiagent.application.repository.ConfirmedMetadataRepository;
import com.aiagent.application.repository.ConfirmedRelationshipRepository;
import com.aiagent.application.repository.ConfirmedResultRepository;
import com.aiagent.application.repository.IdentifierRepository;
import com.aiagent.application.repository.RequestCleanupRepository;
import com.aiagent.core.model.Evidence;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.EvidenceValidity;
import com.aiagent.core.model.LinkValidity;
import com.aiagent.core.model.ProgramTargetRole;
import com.aiagent.core.model.Relationship;
import com.aiagent.core.model.TempEvidence;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 반영 계획을 설계 5.7과 5.9의 순서대로 DB에 적용한다. 판단은 하지 않는다. */
@Component
class FinalizationApplier {

    private final IdentifierRepository identifiers;
    private final ConfirmedMetadataRepository metadata;
    private final ConfirmedResultRepository results;
    private final ConfirmedEvidenceRepository evidence;
    private final ConfirmedRelationshipRepository relationships;
    private final ConfirmedGroupRepository groups;
    private final RequestCleanupRepository cleanup;

    FinalizationApplier(IdentifierRepository identifiers, ConfirmedMetadataRepository metadata,
            ConfirmedResultRepository results, ConfirmedEvidenceRepository evidence,
            ConfirmedRelationshipRepository relationships, ConfirmedGroupRepository groups,
            RequestCleanupRepository cleanup) {
        this.identifiers = identifiers;
        this.metadata = metadata;
        this.results = results;
        this.evidence = evidence;
        this.relationships = relationships;
        this.groups = groups;
        this.cleanup = cleanup;
    }

    /**
     * 계획의 모든 변경과 요청 정리를 수행한다. 하나라도 실패하면 예외가 발생해 호출자의 트랜잭션이 전부 취소된다.
     *
     * @param plan        반영 계획
     * @param validatedAt 유효성을 검토한 시각
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(FinalizationPlan plan, Instant validatedAt) {
        markAffected(plan);
        plan.retiredRootIds().forEach(id -> require(identifiers.retireTargetTree(id) > 0, "삭제 확인 대상", id));
        promote(plan);
        removeRetiredData(plan);
        plan.targetMetadata().forEach(metadata::saveTarget);
        plan.programMetadata().forEach(metadata::saveProgram);
        saveJudgements(plan, validatedAt);

        cleanup.deleteTemporaryData(plan.requestId());
        identifiers.deleteRetiringTargets();
        // 관계와 근거는 서로 참조할 수 있으므로 더 이상 지울 것이 없을 때까지 반복한다.
        while (evidence.deleteUnreferenced() + relationships.deleteUnreferenced() > 0) {
        }
        cleanup.deleteRequestRow(plan.requestId());
    }

    private void markAffected(FinalizationPlan plan) {
        plan.changedEvidenceIds().forEach(id -> evidence.updateValidity(id, EvidenceValidity.CHANGED));
        plan.reviewRelationshipIds().forEach(id -> relationships.updateValidity(id, LinkValidity.NEEDS_REVIEW));
        plan.resultValidity().forEach((targetId, validity) ->
                require(results.updateValidity(targetId, validity), "기존 판단", targetId));
        plan.reviewMembers().forEach(m -> groups.updateValidity(m.programId(), m.targetId(), LinkValidity.NEEDS_REVIEW));
    }

    private void promote(FinalizationPlan plan) {
        plan.promotedProgramIds().forEach(id ->
                require(identifiers.promoteProgram(plan.requestId(), id), "승격할 프로그램", id));
        plan.promotedTargetIds().forEach(id -> {
            require(identifiers.promoteTarget(plan.requestId(), id), "승격할 대상", id);
            identifiers.saveVolume(plan.requestId(), id);
        });
        plan.parentLinks().forEach((id, parentId) ->
                require(identifiers.linkParent(id, parentId), "부모를 연결할 대상", id));
    }

    private void removeRetiredData(FinalizationPlan plan) {
        plan.removedMembers().forEach(m -> groups.deleteMember(m.programId(), m.targetId()));
        plan.deletedRelationshipIds().forEach(relationships::delete);
        plan.retiredTargetIds().forEach(id -> {
            results.delete(id);
            metadata.deleteTarget(id);
        });
    }

    private void saveJudgements(FinalizationPlan plan, Instant validatedAt) {
        EvidenceWriter writer = new EvidenceWriter(plan);
        plan.results().forEach(r -> results.save(r.result(), writer.confirmedIds(r.evidence())));
        plan.revalidations().forEach(r -> require(results.markRevalidated(r.targetId(), r.metadataHash(), r.directHash(),
                r.coverageHash(), validatedAt, r.reclaimableBytes()), "유효성을 확인한 판단", r.targetId()));
        plan.members().forEach(m -> {
            Set<ProgramTargetRole> roles = EnumSet.noneOf(ProgramTargetRole.class);
            roles.addAll(m.roles());
            groups.saveMember(m.member(), roles, writer.confirmedIds(m.evidence()));
        });
    }

    private static void require(boolean applied, String what, long id) {
        if (!applied) {
            throw new IllegalStateException("반영할 수 없습니다. " + what + " ID: " + id);
        }
    }

    /** 임시 근거와 관계를 처음 사용할 때 한 번만 확정하고 새 ID를 기억한다. 계획 단계에서 순환 관계는 제외되었다. */
    private final class EvidenceWriter {

        private final FinalizationPlan plan;
        private final Map<Long, Long> evidenceIds = new HashMap<>();
        private final Map<Long, Long> relationshipIds = new HashMap<>();

        EvidenceWriter(FinalizationPlan plan) {
            this.plan = plan;
        }

        List<Long> confirmedIds(List<EvidenceRef> refs) {
            return refs.stream().map(ref -> ref.evidenceId() != null ? ref.evidenceId() : save(ref.tempEvidenceId()))
                    .distinct().toList();
        }

        private Long save(long tempId) {
            Long saved = evidenceIds.get(tempId);
            if (saved == null) {
                TempEvidence e = plan.evidence().get(tempId);
                Long relationshipId = e.sourceTempRelationshipId() == null ? e.sourceRelationshipId()
                        : saveRelationship(e.sourceTempRelationshipId());
                saved = evidence.insert(new Evidence(null, e.type(), e.source(), e.content(), e.sourceTargetId(),
                        e.sourceProgramId(), e.contentHash(), e.collectedAt(), EvidenceValidity.VALID, relationshipId));
                evidenceIds.put(tempId, saved);
            }
            return saved;
        }

        private Long saveRelationship(long tempId) {
            Long saved = relationshipIds.get(tempId);
            if (saved == null) {
                RelationshipPlan r = plan.relationships().get(tempId);
                List<Long> linked = confirmedIds(r.evidence());
                saved = relationships.save(new Relationship(null, r.key(), r.type(), r.reasoning(), LinkValidity.VALID),
                        r.members(), linked);
                relationshipIds.put(tempId, saved);
            }
            return saved;
        }
    }
}
