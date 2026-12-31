package com.aiagent.mcpserver.tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.aiagent.core.evidence.SourceValidity;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.Evidence;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.EvidenceType;
import com.aiagent.core.model.EvidenceValidity;
import com.aiagent.core.model.LinkValidity;
import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.Relationship;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.SubmissionReviewStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetMetadata;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.model.TempRelationship;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.TargetRepository;
import com.aiagent.core.repository.TempEvidenceRepository;
import com.aiagent.core.repository.TempSubmissionQueryRepository;

import org.springframework.stereotype.Component;

/**
 * 제출이 인용한 근거가 실제로 확보한 것이고, 아직 유효하며, 제출한 대상과 관련 있는지 검사한다.
 * 근거가 판단을 의미상 뒷받침하는지는 검사하지 않는다.
 *
 * <p>출처가 바뀌었는지는 확정 단계와 같은 {@link SourceValidity}로 판단한다. 제출한 뒤에도 바뀔 수 있고 하위 대상의 실패 등은
 * 여기서 확인하지 않으므로, application이 확정할 때 다시 검증한다.
 */
@Component
class SubmittedEvidence {

    private final TempEvidenceRepository tempEvidence;
    private final ConfirmedDataRepository confirmed;
    private final ObservationRepository observations;
    private final TempSubmissionQueryRepository submissions;
    private final TargetRepository targets;

    SubmittedEvidence(TempEvidenceRepository tempEvidence, ConfirmedDataRepository confirmed,
            ObservationRepository observations, TempSubmissionQueryRepository submissions, TargetRepository targets) {
        this.tempEvidence = tempEvidence;
        this.confirmed = confirmed;
        this.observations = observations;
        this.submissions = submissions;
        this.targets = targets;
    }

    /**
     * 모든 근거가 유효하고, 하나 이상이 제출한 대상이나 프로그램에 대한 것인지 확인한다.
     *
     * @param targetIds 제출한 대상
     * @param programId 제출한 그룹의 프로그램. 없으면 null
     * @throws ToolException 사용할 수 없거나, 바뀌었거나, 관련 없는 근거인 경우
     */
    void require(long requestId, List<EvidenceRef> refs, Set<Long> targetIds, Long programId) {
        for (EvidenceRef ref : refs) {
            requireValid(requestId, ref);
        }
        if (refs.stream().noneMatch(ref -> concerns(requestId, ref, targetIds, programId))) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "제출한 대상에 대한 근거가 하나 이상 필요합니다.");
        }
    }

    /**
     * 대상 자체의 메타데이터를 조회한 유효한 근거가 있는지 확인한다. 관련 경로나 관계의 근거는 다른 대상과의 연관을 나타낼 뿐,
     * 이 대상을 정리해도 되는지 확인한 것이 아니다. {@link #require}로 모든 근거의 유효성을 확인한 뒤 호출한다.
     *
     * @throws ToolException 대상 자체의 관찰 근거가 없는 경우
     */
    void requireOwnObservation(long requestId, List<EvidenceRef> refs, TargetObservation target) {
        boolean observed = refs.stream().map(ref -> source(requestId, ref))
                .anyMatch(e -> e.type() == EvidenceType.METADATA && Objects.equals(e.targetId(), target.targetId()));
        if (!observed || target.metadataHash() == null) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE,
                    "정리할 수 있다고 판단하려면 이 대상을 직접 조회한 근거가 필요합니다. get_metadata로 조회한 근거를 함께 제출하세요.");
        }
    }

    /** 근거가 대상이나 그 하위·바로 위 디렉토리, 프로그램, 대상이 참여한 관계에서 나왔는지 확인한다. */
    boolean concerns(long requestId, EvidenceRef ref, Set<Long> targetIds, Long programId) {
        Source e = source(requestId, ref);
        return programId != null && Objects.equals(e.programId(), programId)
                || members(requestId, e).stream().anyMatch(m -> targetIds.contains(m.targetId()))
                || e.targetId() != null && isNear(requestId, e.targetId(), targetIds);
    }

    /** 근거의 종류와 출처. 임시 근거와 확정 근거를 같은 방법으로 다루기 위해 사용한다. */
    record Source(EvidenceType type, Long targetId, Long programId, Long relationshipId, Long tempRelationshipId) {
    }

    /** 유효성을 확인한 근거의 출처를 구한다. */
    Source source(long requestId, EvidenceRef ref) {
        if (ref.tempEvidenceId() != null) {
            TempEvidence e = tempEvidence.find(requestId, ref.tempEvidenceId()).orElseThrow();
            return new Source(e.type(), e.sourceTargetId(), e.sourceProgramId(), e.sourceRelationshipId(),
                    e.sourceTempRelationshipId());
        }
        Evidence e = confirmed.findVisibleEvidence(requestId, ref.evidenceId()).orElseThrow();
        return new Source(e.type(), e.sourceTargetId(), e.sourceProgramId(), e.sourceRelationshipId(), null);
    }

    /** 근거의 출처인 관계에 참여한 대상. 관계에서 나온 근거가 아니면 비어 있다. */
    List<RelationshipMember> members(long requestId, Source e) {
        List<RelationshipMember> members = new ArrayList<>();
        if (e.tempRelationshipId() != null) {
            members.addAll(submissions.findRelationshipMembers(requestId, e.tempRelationshipId()));
        }
        if (e.relationshipId() != null) {
            members.addAll(confirmed.findRelationshipMembers(requestId, e.relationshipId()));
        }
        return members;
    }

    /** 근거의 출처인 관계가 사용한 근거. 관계에서 나온 근거가 아니면 비어 있다. */
    List<EvidenceRef> relationshipEvidence(long requestId, Source e) {
        List<EvidenceRef> refs = new ArrayList<>();
        if (e.tempRelationshipId() != null) {
            refs.addAll(submissions.findRelationshipEvidence(requestId, e.tempRelationshipId()));
        }
        if (e.relationshipId() != null) {
            confirmed.findRelationshipEvidenceIds(requestId, e.relationshipId()).stream().map(EvidenceRef::confirmed)
                    .forEach(refs::add);
        }
        return refs;
    }

    private boolean isNear(long requestId, long sourceTarget, Set<Long> targetIds) {
        if (targetIds.contains(sourceTarget)) {
            return true;
        }
        Target source = targets.findInRequest(requestId, sourceTarget).orElse(null);
        if (source == null) {
            return false;
        }
        Path sourcePath = Path.of(source.absolutePath());
        return targetIds.stream().flatMap(id -> targets.findInRequest(requestId, id).stream())
                .map(target -> Path.of(target.absolutePath()))
                .anyMatch(path -> sourcePath.startsWith(path) || sourcePath.equals(path.getParent()));
    }

    private void requireValid(long requestId, EvidenceRef ref) {
        boolean exists = ref.tempEvidenceId() != null ? tempEvidence.find(requestId, ref.tempEvidenceId()).isPresent()
                : confirmed.findVisibleEvidence(requestId, ref.evidenceId()).isPresent();
        if (!exists) {
            throw new ToolException(ToolErrorCode.NOT_ALLOWED,
                    "이번 요청에서 사용할 수 없는 근거 ID입니다: " + EvidenceWriter.format(ref));
        }
        if (!isValid(requestId, ref, new HashSet<>())) {
            throw new ToolException(ToolErrorCode.EVIDENCE_OUTDATED, "수집한 뒤 바뀌었거나 이번 요청에서 확인하지 못해 사용할 수 없는 근거입니다: "
                    + EvidenceWriter.format(ref) + ". get_metadata나 get_installed_programs로 다시 조회해 새 근거(T-)를 사용하고,"
                    + " 관계의 근거이면 관계를 새 근거로 다시 제출하세요. 확인할 수 없으면 이 근거를 빼고 제출하세요.");
        }
    }

    /** @param following 근거를 확인하는 중인 관계. 근거를 따라가다 다시 만나면 순환이므로 유효하지 않다 */
    private boolean isValid(long requestId, EvidenceRef ref, Set<String> following) {
        if (ref.tempEvidenceId() != null) {
            TempEvidence e = tempEvidence.find(requestId, ref.tempEvidenceId()).orElse(null);
            return e != null && e.validityStatus() == EvidenceValidity.VALID
                    && (e.sourceTargetId() == null || isSameObservation(requestId, e))
                    && (e.sourceProgramId() == null || observations.findProgram(requestId, e.sourceProgramId())
                            .filter(SourceValidity::isObserved).isPresent())
                    && (e.sourceRelationshipId() == null
                            || isConfirmedRelationshipValid(requestId, e.sourceRelationshipId(), following))
                    && (e.sourceTempRelationshipId() == null
                            || isTempRelationshipValid(requestId, e.sourceTempRelationshipId(), following));
        }
        Evidence e = confirmed.findVisibleEvidence(requestId, ref.evidenceId()).orElse(null);
        // 출처를 모르는 확정 근거(외부 검색 등)는 지금도 유효한지 확인할 방법이 없다.
        return e != null && e.validityStatus() == EvidenceValidity.VALID
                && (e.sourceTargetId() != null || e.sourceProgramId() != null || e.sourceRelationshipId() != null)
                && (e.sourceTargetId() == null || isTargetUnchanged(requestId, e.sourceTargetId()))
                && (e.sourceProgramId() == null || isProgramUnchanged(requestId, e.sourceProgramId()))
                && (e.sourceRelationshipId() == null
                        || isConfirmedRelationshipValid(requestId, e.sourceRelationshipId(), following));
    }

    /**
     * 근거를 수집한 뒤 대상을 다시 조회해 값이 바뀌지 않았는지 확인한다. 끝까지 조회하지 못해 지문이 없는 대상도 보류 판단은
     * 제출할 수 있도록 지문이 없는 것은 거부하지 않는다. 이런 판단은 확정할 때 제외된다.
     */
    private boolean isSameObservation(long requestId, TempEvidence e) {
        TargetObservation o = observations.findTarget(requestId, e.sourceTargetId()).orElse(null);
        return o != null && Objects.equals(o.metadataHash(), e.sourceMetadataHash())
                && Objects.equals(o.directMetadataHash(), e.sourceDirectHash())
                && Objects.equals(o.coverageHash(), e.sourceCoverageHash());
    }

    /** 확정 근거의 대상을 이번 요청에서 끝까지 관찰했고 확정할 때와 같은지 확인한다. */
    private boolean isTargetUnchanged(long requestId, long targetId) {
        Target target = targets.findInRequest(requestId, targetId).orElse(null);
        TargetObservation o = observations.findTarget(requestId, targetId).orElse(null);
        TargetMetadata before = confirmed.findTargetMetadata(requestId, targetId).orElse(null);
        return target != null && o != null && before != null && SourceValidity.isComplete(o)
                && SourceValidity.isSameVolume(target, o) && SourceValidity.isSameNearby(before, o)
                && SourceValidity.isSameTree(before, o);
    }

    private boolean isProgramUnchanged(long requestId, long programId) {
        ProgramObservation o = observations.findProgram(requestId, programId).orElse(null);
        ProgramMetadata before = confirmed.findProgramMetadata(programId).orElse(null);
        return o != null && SourceValidity.isObserved(o) && !SourceValidity.isChanged(before, o);
    }

    private boolean isTempRelationshipValid(long requestId, long relationshipId, Set<String> following) {
        TempRelationship r = submissions.findRelationship(requestId, relationshipId).orElse(null);
        return r != null && r.reviewStatus() == SubmissionReviewStatus.VALID
                && areValid(requestId, "T-" + relationshipId, submissions.findRelationshipEvidence(requestId, relationshipId),
                        following);
    }

    private boolean isConfirmedRelationshipValid(long requestId, long relationshipId, Set<String> following) {
        Relationship r = confirmed.findRelationship(requestId, relationshipId).orElse(null);
        if (r == null || r.validityStatus() != LinkValidity.VALID) {
            return false;
        }
        List<RelationshipMember> members = confirmed.findRelationshipMembers(requestId, relationshipId);
        boolean memberDeleted = members.stream().flatMap(m -> observations.findTarget(requestId, m.targetId()).stream())
                .anyMatch(o -> o.changeStatus() == ChangeStatus.DELETED_CONFIRMED);
        // 이번 요청에서 같은 관계를 다른 내용으로 다시 제출했으면 확정할 때 이전 관계를 대체한다.
        boolean replaced = submissions.findValidRelationshipByKey(requestId, r.relationshipKey())
                .filter(now -> !now.relationshipType().equals(r.relationshipType()) || !now.reasoning().equals(r.reasoning())
                        || !Set.copyOf(submissions.findRelationshipMembers(requestId, now.id())).equals(Set.copyOf(members)))
                .isPresent();
        return !memberDeleted && !replaced && areValid(requestId, "C-" + relationshipId,
                confirmed.findRelationshipEvidenceIds(requestId, relationshipId).stream().map(EvidenceRef::confirmed).toList(),
                following);
    }

    /** 관계가 사용한 근거가 있고 모두 유효한지 확인한다. */
    private boolean areValid(long requestId, String relationship, List<EvidenceRef> refs, Set<String> following) {
        if (refs.isEmpty() || !following.add(relationship)) {
            return false;
        }
        boolean valid = refs.stream().allMatch(ref -> isValid(requestId, ref, following));
        following.remove(relationship);
        return valid;
    }


    /**
     * 관계가 자기 자신에게서 나온 근거를 사용하지 않는지 확인한다. 확정 관계를 거치는 순환은 확정할 때 application이 검사한다.
     *
     * @throws ToolException 근거를 따라가면 같은 관계에 이르는 경우
     */
    void requireNotCircular(long requestId, String relationshipKey, List<EvidenceRef> refs) {
        List<EvidenceRef> remaining = new ArrayList<>(refs);
        Set<Long> visited = new HashSet<>();
        while (!remaining.isEmpty()) {
            EvidenceRef ref = remaining.removeLast();
            Long source = ref.tempEvidenceId() == null ? null
                    : tempEvidence.find(requestId, ref.tempEvidenceId()).orElseThrow().sourceTempRelationshipId();
            if (source == null || !visited.add(source)) {
                continue;
            }
            TempRelationship r = submissions.findRelationship(requestId, source).orElseThrow();
            if (r.relationshipKey().equals(relationshipKey)) {
                throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "관계 자신을 근거로 사용할 수 없습니다.");
            }
            remaining.addAll(submissions.findRelationshipEvidence(requestId, source));
        }
    }
}
