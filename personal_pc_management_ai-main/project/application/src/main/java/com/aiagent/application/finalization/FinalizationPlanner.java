package com.aiagent.application.finalization;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.aiagent.application.finalization.FinalizationPlan.MemberPlan;
import com.aiagent.application.finalization.FinalizationPlan.RelationshipPlan;
import com.aiagent.application.finalization.FinalizationPlan.ResultPlan;
import com.aiagent.application.finalization.FinalizationPlan.Revalidation;
import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.EvidenceView;
import com.aiagent.application.finalization.RequestResultView.GroupView;
import com.aiagent.application.finalization.RequestResultView.Grouping;
import com.aiagent.application.finalization.RequestResultView.JudgementView;
import com.aiagent.application.finalization.RequestResultView.Storage;
import com.aiagent.application.finalization.RequestResultView.TargetView;
import com.aiagent.application.repository.FinalizationQueryRepository;
import com.aiagent.application.repository.ProgramMember;
import com.aiagent.application.repository.RequestSnapshot;
import com.aiagent.core.evidence.SourceValidity;
import com.aiagent.core.model.*;
import com.aiagent.core.repository.TargetRepository;

/**
 * 요청 하나의 최종 검증을 수행하고 반영 계획을 만든다. DB를 읽기만 하며 변경하지 않는다.
 *
 * <p>확인할 수 없는 값은 유효하다고 보지 않고, 새 결과를 제외하거나 기존 정보를 유지한다.
 * 한 번 사용하고 버리는 객체이며, 같은 DB 상태와 입력이면 항상 같은 계획을 만든다.
 */
final class FinalizationPlanner {

    private final FinalizationQueryRepository query;
    private final TargetRepository targetRepository;
    private final RequestSnapshot s;
    private final FinalizationInput input;
    private final Instant endedAt;

    /** 탐색이 완전히 끝나 현재 관찰값을 믿을 수 있는 대상 */
    private final Set<Long> observed = new TreeSet<>();
    /** 관찰한 저장 장치가 확정할 때와 같은지 확인하지 못한 대상. 확정, 삭제, 재사용에 사용할 수 없다. */
    private final Set<Long> volumeUnverified = new TreeSet<>();
    /** 모순 없이 삭제가 확정된 요청 대상 */
    private final Set<Long> deleted = new TreeSet<>();
    private final Set<Long> retiredRoots = new TreeSet<>();
    private final Set<Long> retired = new TreeSet<>();
    private final Set<Long> pathConflicts = new TreeSet<>();
    private final Set<Long> promotedTargets = new TreeSet<>();
    private final Set<Long> changedEvidence = new TreeSet<>();
    private final Set<Long> reviewRelationships = new TreeSet<>();
    private final Set<Long> deletedRelationships = new TreeSet<>();
    private final Map<Long, ExclusionReason> exclusions = new TreeMap<>();
    private final Set<Long> confirmedResults = new TreeSet<>();
    private final Set<Long> revalidated = new TreeSet<>();
    private final Map<Long, ResultValidity> resultValidity = new TreeMap<>();
    private final Map<Long, TempEvidence> usedEvidence = new TreeMap<>();
    private final Map<Long, RelationshipPlan> usedRelationships = new TreeMap<>();
    private final Map<ProgramMember, MemberPlan> members = new LinkedHashMap<>();
    private final Set<ProgramMember> reviewMembers = new LinkedHashSet<>();
    private final Set<ProgramMember> removedMembers = new LinkedHashSet<>();
    private Grouping grouping;

    /**
     * @param query            확정 데이터 조회
     * @param targetRepository 부모로 연결할 확정 폴더 조회
     * @param snapshot         요청 데이터
     * @param input            호출자가 확인한 내용
     * @param endedAt          요청 종료 시각
     */
    FinalizationPlanner(FinalizationQueryRepository query, TargetRepository targetRepository, RequestSnapshot snapshot,
            FinalizationInput input, Instant endedAt) {
        this.query = query;
        this.targetRepository = targetRepository;
        this.s = snapshot;
        this.input = input;
        this.endedAt = endedAt;
    }

    /**
     * 정상 완료 또는 일부 완료의 반영 계획을 만든다.
     *
     * @return 반영할 변경과 표시용 결과
     */
    FinalizationPlan plan() {
        analyze();
        ReclaimableCalculator calculator = calculator();
        Set<Long> promotedPrograms = promotedPrograms();
        Completion completion = isPartial() ? Completion.PARTIALLY_COMPLETED : Completion.COMPLETED;
        return new FinalizationPlan(s.request().id(), List.copyOf(retiredRoots), List.copyOf(retired),
                List.copyOf(promotedTargets), parentLinks(), List.copyOf(promotedPrograms), targetMetadata(),
                programMetadata(promotedPrograms), List.copyOf(changedEvidence), List.copyOf(reviewRelationships),
                List.copyOf(deletedRelationships), usedEvidence, usedRelationships,
                confirmedResults.stream().map(id -> resultPlan(id, calculator)).toList(),
                revalidated.stream().map(id -> revalidation(id, calculator)).toList(), resultValidity,
                List.copyOf(members.values()), List.copyOf(reviewMembers), List.copyOf(removedMembers),
                view(completion, true, null, calculator), view(completion, false, null, calculator));
    }

    /**
     * 확정하지 않는 종료의 표시용 결과를 만든다. 이전 판단은 저장된 상태 그대로 표시한다.
     *
     * @param completion 사용자 중단 또는 전체 분석 불가 오류
     * @param message    종료 이유
     * @return 표시용 결과
     */
    RequestResultView viewWithoutApplying(Completion completion, String message) {
        analyze();
        return view(completion, false, message, calculator());
    }

    /** 확정하지 않고, 분석을 시작하기 전에 기존 판단과 저장 장치만 검토한다. */
    PreviousJudgementReviewer.Review review() {
        analyze();
        return new PreviousJudgementReviewer.Review(Set.copyOf(revalidated), Set.copyOf(volumeUnverified));
    }

    private void analyze() {
        findVolumeUnverified();
        findObserved();
        findDeleted();
        findPromotable();
        findChangedEvidence();
        checkResults();
        checkPreviousResults();
        checkGrouping();
        findMembersToReview();
        reviewAffectedGroups();
        collectUsedEvidence();
    }

    // ---- 관찰, 삭제, 승격 --------------------------------------------------------------------------------

    /**
     * 다른 저장 장치의 정보로 확정 데이터를 바꾸지 않도록 장치를 비교한다. 확정 대상에 저장된 식별값이 없으면 같은 장치라고 볼
     * 근거가 없으므로 확인하지 못한 것으로 본다. 새 대상은 가장 가까운 확정 상위 대상이 다른 장치의 것이면 확정하지 않는다.
     */
    private void findVolumeUnverified() {
        Map<String, String> confirmedVolumes = new HashMap<>();
        s.targets().values().stream()
                .filter(t -> t.registrationStatus() == RegistrationStatus.CONFIRMED && !isReportedDeleted(t.id()))
                .forEach(t -> confirmedVolumes.put(t.absolutePath(), t.volumeId()));
        for (TargetObservation o : s.observations().values()) {
            Target target = s.targets().get(o.targetId());
            boolean verified = SourceValidity.isSameVolume(target, o);
            if (verified && target.registrationStatus() != RegistrationStatus.CONFIRMED) {
                String nearest = nearestVolume(Paths.parent(target.absolutePath()), confirmedVolumes);
                verified = nearest == null || nearest.equals(o.volumeId());
            }
            if (!verified) {
                volumeUnverified.add(o.targetId());
            }
        }
    }

    /** 식별값이 있는 가장 가까운 확정 상위 대상의 장치를 찾는다. 지나온 경로의 결과를 저장해 같은 조회를 반복하지 않는다. */
    private String nearestVolume(String path, Map<String, String> volumes) {
        List<String> passed = new ArrayList<>();
        String found = null;
        for (String current = path; current != null && found == null; current = Paths.parent(current)) {
            if (!volumes.containsKey(current)) {
                volumes.put(current, targetRepository.findConfirmedByPath(current)
                        .filter(t -> !isReportedDeleted(t.id())).map(Target::volumeId).orElse(null));
            }
            found = volumes.get(current);
            passed.add(current);
        }
        for (String current : passed) {
            volumes.put(current, found);
        }
        return found;
    }

    private void findObserved() {
        Set<String> affectedAncestors = new HashSet<>();
        s.observations().values().stream().filter(o -> o.scanStatus() != ScanStatus.SUCCESS).forEach(o -> {
            String path = Paths.parent(s.targets().get(o.targetId()).absolutePath());
            while (path != null && affectedAncestors.add(path)) {
                path = Paths.parent(path);
            }
        });
        for (TargetObservation o : s.observations().values()) {
            String path = s.targets().get(o.targetId()).absolutePath();
            if (SourceValidity.isComplete(o) && !affectedAncestors.contains(path)
                    && !volumeUnverified.contains(o.targetId())) {
                observed.add(o.targetId());
            }
        }
    }


    private void findDeleted() {
        Set<String> existingFolders = new HashSet<>();
        for (long id : observed) {
            String path = Paths.parent(s.targets().get(id).absolutePath());
            while (path != null && existingFolders.add(path)) {
                path = Paths.parent(path);
            }
        }
        for (TargetObservation o : s.observations().values()) {
            Target target = s.targets().get(o.targetId());
            // 삭제되었다는 폴더 안에서 존재가 확인된 대상이 있으면 관찰이 서로 모순되므로 기존 정보를 유지한다.
            // 파일이 폴더로 교체된 경우에는 새 폴더의 하위 대상이므로 모순이 아니다.
            if (!isReportedDeleted(target.id()) || volumeUnverified.contains(target.id())
                    || target.type() == TargetType.DIRECTORY && existingFolders.contains(target.absolutePath())) {
                continue;
            }
            deleted.add(target.id());
            if (target.registrationStatus() == RegistrationStatus.CONFIRMED) {
                retiredRoots.add(target.id());
                retired.addAll(query.findConfirmedTree(target.id()));
            }
        }
        deleted.addAll(retired);
        List<String> rootPaths = retiredRoots.stream().map(id -> s.targets().get(id).absolutePath()).toList();
        retiredRoots.removeIf(id -> rootPaths.stream()
                .anyMatch(root -> Paths.isUnder(s.targets().get(id).absolutePath(), root)));
    }

    private void findPromotable() {
        query.findConfirmedWithSamePath(s.request().id()).forEach((provisionalId, confirmedId) -> {
            if (!retired.contains(confirmedId)) {
                pathConflicts.add(provisionalId);
            }
        });
        for (long id : observed) {
            List<Long> chain = new ArrayList<>();
            Target target = s.targets().get(id);
            while (target != null && target.registrationStatus() == RegistrationStatus.PROVISIONAL) {
                chain.add(target.id());
                target = target.parentId() == null ? null : s.targets().get(target.parentId());
            }
            if (chain.stream().noneMatch(link -> pathConflicts.contains(link) || isReportedDeleted(link))) {
                promotedTargets.addAll(chain);
            }
        }
    }

    private boolean isRegistered(long targetId, RegistrationStatus status) {
        return s.targets().get(targetId).registrationStatus() == status;
    }

    private boolean isReportedDeleted(long targetId) {
        TargetObservation o = s.observations().get(targetId);
        return o != null && o.changeStatus() == ChangeStatus.DELETED_CONFIRMED;
    }

    /** 존재가 확인되었고 확정 데이터가 참조할 수 있는 대상인지 확인한다. */
    private boolean isUsable(long targetId) {
        return observed.contains(targetId) && !retired.contains(targetId)
                && (isRegistered(targetId, RegistrationStatus.CONFIRMED) || promotedTargets.contains(targetId));
    }

    // ---- 근거 ----------------------------------------------------------------------------------------

    private void findChangedEvidence() {
        Set<Long> changedTargets = new TreeSet<>(retired);
        Set<Long> onlyDeepChanged = new TreeSet<>();
        for (long id : observed) {
            TargetMetadata before = s.metadata().get(id);
            TargetObservation now = s.observations().get(id);
            if (before == null) {
                continue;
            }
            boolean sameNearby = SourceValidity.isSameNearby(before, now);
            boolean sameTree = SourceValidity.isSameTree(before, now);
            if (sameNearby && !sameTree && input.unaffectedTargetIds().contains(id)) {
                onlyDeepChanged.add(id);
            } else if (!sameNearby || !sameTree) {
                changedTargets.add(id);
            }
        }
        changedEvidence.addAll(query.findEvidenceIdsBySource(changedTargets, changedPrograms(), Set.of()));
        // 하위 변경의 영향이 없다고 확인된 범위는 그 대상의 판단뿐이다. 다른 곳에서도 쓰는 근거는 변경된 것으로 본다.
        for (long id : query.findEvidenceIdsBySource(onlyDeepChanged, Set.of(), Set.of())) {
            Set<Long> one = Set.of(id);
            if (!onlyDeepChanged.containsAll(query.findResultTargetIdsByEvidence(one))
                    || !query.findRelationshipIdsByEvidence(one).isEmpty() || !query.findMembersByEvidence(one).isEmpty()) {
                changedEvidence.add(id);
            }
        }
        deletedRelationships.addAll(query.findRelationshipIdsByMember(retired));
        spreadEvidenceChange();
        // 새 관계의 유효성은 앞에서 찾은 변경에 따라 달라지므로 하나씩 확인하고 영향을 반영한다.
        for (TempRelationship r : s.relationships().values()) {
            Relationship before = query.findRelationshipByKey(r.relationshipKey()).orElse(null);
            if (before != null && isConfirmableRelationship(r.id()) && isMeaningChanged(before, r)
                    && reviewRelationships.add(before.id())) {
                spreadEvidenceChange();
            }
        }
    }

    /** 같은 식별 키의 확정 관계와 유형, 이유, 참여 대상 중 하나라도 다른지 확인한다. 이유의 차이는 의미가 같은지 알 수 없어 변경으로 본다. */
    private boolean isMeaningChanged(Relationship before, TempRelationship now) {
        return !before.relationshipType().equals(now.relationshipType()) || !before.reasoning().equals(now.reasoning())
                || !Set.copyOf(query.findRelationshipMembers(before.id()))
                        .equals(Set.copyOf(s.relationshipMembers().get(now.id())));
    }

    /** 변경된 근거와 관계에 간접적으로 의존하는 근거와 관계까지 찾는다. */
    private void spreadEvidenceChange() {
        boolean grown = true;
        while (grown) {
            reviewRelationships.addAll(query.findRelationshipIdsByEvidence(changedEvidence));
            reviewRelationships.removeAll(deletedRelationships);
            Set<Long> affected = new TreeSet<>(reviewRelationships);
            affected.addAll(deletedRelationships);
            grown = changedEvidence.addAll(query.findEvidenceIdsBySource(Set.of(), Set.of(), affected));
        }
    }

    /** 설치 정보가 바뀌었거나 제거되었을 수 있는 프로그램. 조회하지 못한 프로그램은 바뀐 것으로 보지 않는다. */
    private Set<Long> changedPrograms() {
        return s.programObservations().stream()
                .filter(o -> SourceValidity.isChanged(query.findProgramMetadata(o.programId()).orElse(null), o))
                .map(ProgramObservation::programId).collect(Collectors.toCollection(TreeSet::new));
    }


    /**
     * 새로 발견했거나 바뀐 프로그램의 설치 위치. 이전 판단이 그 프로그램을 근거로 삼지 않았어도 위치가 겹치면 다시 확인해야 한다.
     * 제거 가능성은 다음 요청에서도 반복해서 관찰되므로 여기에 넣지 않고, 근거로 연결된 판단만 재검토한다.
     */
    private Set<String> changedInstallLocations() {
        Set<String> locations = new HashSet<>();
        for (ProgramObservation o : s.programObservations()) {
            if (o.changeStatus() == ProgramChangeStatus.NEW_OBSERVATION || o.changeStatus() == ProgramChangeStatus.CHANGED) {
                locations.add(o.installLocation());
                query.findProgramMetadata(o.programId()).map(ProgramMetadata::installLocation).ifPresent(locations::add);
            }
        }
        locations.remove(null);
        return locations.stream().map(location -> location.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    /** 레지스트리에 적힌 위치는 실제 경로와 대소문자가 다를 수 있으므로 구분하지 않고 비교한다. */
    private boolean overlaps(long targetId, Set<String> locations) {
        String path = s.targets().get(targetId).absolutePath().toLowerCase(Locale.ROOT);
        return locations.stream().anyMatch(location -> path.equals(location) || Paths.isUnder(path, location)
                || Paths.isUnder(location, path));
    }


    /** 근거가 있고 모두 확정할 수 있는지 확인한다. */
    private boolean isSupported(Collection<EvidenceRef> refs) {
        return refs != null && !refs.isEmpty() && refs.stream().allMatch(ref -> ref.evidenceId() != null
                ? isVerified(ref.evidenceId()) : isConfirmable(s.evidence().get(ref.tempEvidenceId())));
    }

    /** 근거를 수집한 뒤 출처가 바뀌지 않았고 출처를 모두 확인할 수 있는지 본다. 수집 당시 지문을 알 수 없으면 false이다. */
    private boolean isConfirmable(TempEvidence e) {
        return e.validityStatus() == EvidenceValidity.VALID
                && (e.sourceTargetId() == null || isUsable(e.sourceTargetId())
                        && SourceValidity.matches(s.observations().get(e.sourceTargetId()), e.sourceMetadataHash(), e.sourceDirectHash(),
                                e.sourceCoverageHash()))
                && (e.sourceProgramId() == null || isObservedProgram(e.sourceProgramId()))
                && (e.sourceRelationshipId() == null || isVerifiedRelationship(e.sourceRelationshipId()))
                && (e.sourceTempRelationshipId() == null || isConfirmableRelationship(e.sourceTempRelationshipId()));
    }

    private boolean isConfirmableRelationship(long id) {
        TempRelationship r = s.relationships().get(id);
        List<RelationshipMember> participants = s.relationshipMembers().get(id);
        return isLatest(r) && r.reviewStatus() == SubmissionReviewStatus.VALID && !r.reasoning().isBlank()
                && !participants.isEmpty() && participants.stream().allMatch(m -> isUsable(m.targetId()))
                && !dependsOnRelationship(s.relationshipEvidence().get(id), r.relationshipKey(), new HashSet<>())
                && isSupported(s.relationshipEvidence().get(id));
    }

    private boolean isLatest(TempRelationship r) {
        return s.relationships().values().stream().noneMatch(other -> other.groupingRevision() > r.groupingRevision()
                && other.relationshipKey().equals(r.relationshipKey()));
    }

    /** 기존 확정 근거의 출처를 이번 요청에서 다시 확인했고 변경이 없는지 확인한다. 출처를 알 수 없으면 false이다. */
    private boolean isVerified(long evidenceId) {
        Evidence e = query.findEvidence(evidenceId).orElse(null);
        if (e == null || e.validityStatus() != EvidenceValidity.VALID || changedEvidence.contains(evidenceId)
                || (e.sourceTargetId() == null && e.sourceProgramId() == null && e.sourceRelationshipId() == null)) {
            return false;
        }
        return (e.sourceTargetId() == null
                        || isKnownTarget(e.sourceTargetId()) && s.metadata().containsKey(e.sourceTargetId()))
                && (e.sourceProgramId() == null || isObservedProgram(e.sourceProgramId()))
                && (e.sourceRelationshipId() == null || isVerifiedRelationship(e.sourceRelationshipId()));
    }

    private boolean isObservedProgram(long programId) {
        return s.programObservations().stream().anyMatch(o -> o.programId() == programId && SourceValidity.isObserved(o));
    }

    private boolean isKnownTarget(long targetId) {
        return s.targets().containsKey(targetId) && isUsable(targetId);
    }

    private boolean isVerifiedRelationship(long id) {
        Relationship r = query.findRelationship(id).orElse(null);
        return r != null && r.validityStatus() == LinkValidity.VALID
                && !reviewRelationships.contains(id) && !deletedRelationships.contains(id)
                && !dependsOnRelationship(refsAfterApplying(r), r.relationshipKey(), new HashSet<>())
                && isSupported(confirmedRefs(query.findRelationshipEvidenceIds(id)));
    }

    /**
     * 근거의 출처를 따라가면 주어진 식별 키의 관계에 이르는지 확인한다. 자신을 근거로 삼는 순환 관계는 유효하지 않다 (설계 5.6).
     * 임시 관계를 확정하면 같은 키의 확정 관계를 대체하므로, 임시와 확정을 구분하지 않고 식별 키로 비교한다.
     *
     * @param visited 이미 따라간 관계. 다른 관계끼리의 순환에서도 탐색이 끝나도록 한다
     */
    private boolean dependsOnRelationship(List<EvidenceRef> refs, String key, Set<String> visited) {
        for (EvidenceRef ref : refs == null ? List.<EvidenceRef>of() : refs) {
            Long confirmedId;
            Long tempId = null;
            if (ref.evidenceId() != null) {
                confirmedId = query.findEvidence(ref.evidenceId()).map(Evidence::sourceRelationshipId).orElse(null);
            } else {
                confirmedId = s.evidence().get(ref.tempEvidenceId()).sourceRelationshipId();
                tempId = s.evidence().get(ref.tempEvidenceId()).sourceTempRelationshipId();
            }
            if (tempId != null && visited.add("temp:" + tempId)
                    && (s.relationships().get(tempId).relationshipKey().equals(key)
                            || dependsOnRelationship(s.relationshipEvidence().get(tempId), key, visited))) {
                return true;
            }
            if (confirmedId != null && visited.add("confirmed:" + confirmedId)) {
                Relationship r = query.findRelationship(confirmedId).orElseThrow();
                if (r.relationshipKey().equals(key) || dependsOnRelationship(refsAfterApplying(r), key, visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 확정 관계의 현재 근거와, 이번에 이 관계를 대체할 수 있는 임시 관계의 근거를 함께 구한다. */
    private List<EvidenceRef> refsAfterApplying(Relationship r) {
        List<EvidenceRef> refs = new ArrayList<>(confirmedRefs(query.findRelationshipEvidenceIds(r.id())));
        s.relationships().values().stream()
                .filter(t -> t.relationshipKey().equals(r.relationshipKey()) && isLatest(t))
                .forEach(t -> refs.addAll(s.relationshipEvidence().getOrDefault(t.id(), List.of())));
        return refs;
    }

    private static List<EvidenceRef> confirmedRefs(List<Long> ids) {
        return ids.stream().map(EvidenceRef::confirmed).toList();
    }

    // ---- 이번 판단과 기존 판단 ----------------------------------------------------------------------------

    private void checkResults() {
        for (TempAnalysisResult r : s.results().values()) {
            ExclusionReason reason = exclusionReason(r);
            if (reason == null) {
                confirmedResults.add(r.targetId());
            } else {
                exclusions.put(r.targetId(), reason);
            }
        }
    }

    private ExclusionReason exclusionReason(TempAnalysisResult r) {
        long id = r.targetId();
        RequestTarget state = s.requestTargets().get(id);
        TargetObservation o = s.observations().get(id);
        if (r.reviewStatus() == ResultReviewStatus.NEEDS_REVIEW || state.reanalysisRequired()) {
            return ExclusionReason.REVIEW_REQUIRED;
        }
        if (state.analysisStatus() != TargetAnalysisStatus.COMPLETED) {
            return ExclusionReason.ANALYSIS_INCOMPLETE;
        }
        if (deleted.contains(id)) {
            return ExclusionReason.FINGERPRINT_MISMATCH;
        }
        if (!observed.contains(id)) {
            return ExclusionReason.OBSERVATION_INCOMPLETE;
        }
        if (!isUsable(id)) {
            return ExclusionReason.PATH_CONFLICT;
        }
        if (r.purpose().isBlank() || r.confirmedFacts().isBlank() || r.analysisScope().isBlank()) {
            return ExclusionReason.INVALID_CONTENT;
        }
        if (o.protectionStatus() == ProtectionStatus.PROTECTED || isForbiddenCandidate(o, r.decisionStatus())) {
            return ExclusionReason.PROTECTION_POLICY;
        }
        if (!SourceValidity.matches(o, r.analyzedMetadataHash(), r.analyzedDirectHash(), r.analyzedCoverageHash())) {
            return ExclusionReason.FINGERPRINT_MISMATCH;
        }
        if (!isSupported(s.resultEvidence().get(r.id()))) {
            return ExclusionReason.EVIDENCE_INVALID;
        }
        return r.decisionStatus() == DecisionStatus.ON_HOLD && hasUnconfirmedPreviousEvidence(id)
                ? ExclusionReason.PREVIOUS_KEPT : null;
    }

    /** 보호 여부를 모르는 대상과, 하위에 보호 대상이나 보호 여부를 모르는 항목이 있는 폴더는 정리 후보로 확정할 수 없다. */
    private static boolean isForbiddenCandidate(TargetObservation o, DecisionStatus decision) {
        return isReclaimable(decision) && (o.protectionStatus() != ProtectionStatus.GENERAL || o.containsGuarded());
    }

    private static boolean isReclaimable(DecisionStatus decision) {
        return decision == DecisionStatus.CANDIDATE || decision == DecisionStatus.PROGRAM_REMOVAL_ONLY;
    }


    /** 변경이 확인된 것이 아니라 이번 범위에서 다시 확인하지 못한 근거가 기존 판단에 있는지 확인한다. */
    private boolean hasUnconfirmedPreviousEvidence(long targetId) {
        AnalysisResult previous = s.previousResults().get(targetId);
        return previous != null && previous.decisionStatus() != DecisionStatus.ON_HOLD
                && query.findResultEvidenceIds(previous.id()).stream()
                        .anyMatch(id -> !changedEvidence.contains(id) && !isVerified(id));
    }

    private void checkPreviousResults() {
        query.findResultTargetIdsByEvidence(changedEvidence)
                .forEach(id -> resultValidity.put(id, ResultValidity.NEEDS_REVIEW));
        Set<String> installLocations = changedInstallLocations();
        for (AnalysisResult previous : s.previousResults().values()) {
            long id = previous.targetId();
            // 탐색 실패나 미탐색 대상은 관찰값과 판단을 모두 유지한다.
            if (!observed.contains(id) || resultValidity.containsKey(id)) {
                continue;
            }
            if (isAnalysisFailed(id) || !isUnchangedSinceReview(previous) || overlaps(id, installLocations)
                    || isForbiddenCandidate(s.observations().get(id), previous.decisionStatus())) {
                resultValidity.put(id, ResultValidity.NEEDS_REVIEW);
            } else if (previous.validityStatus() == ResultValidity.NEEDS_REVIEW) {
                continue;
            } else if (isSupported(confirmedRefs(query.findResultEvidenceIds(previous.id())))) {
                revalidated.add(id);
            } else {
                resultValidity.put(id, ResultValidity.EVIDENCE_UNVERIFIED);
            }
        }
        resultValidity.keySet().removeAll(confirmedResults);
        resultValidity.keySet().removeAll(retired);
        revalidated.removeAll(confirmedResults);
    }

    private boolean isAnalysisFailed(long targetId) {
        ExclusionReason reason = exclusions.get(targetId);
        TargetAnalysisStatus status = s.requestTargets().get(targetId).analysisStatus();
        return reason != null && reason != ExclusionReason.PREVIOUS_KEPT
                || s.requestTargets().get(targetId).reanalysisRequired()
                || s.batchTargetIds().contains(targetId)
                        && status != TargetAnalysisStatus.COMPLETED && status != TargetAnalysisStatus.PENDING;
    }

    /** 마지막 검토 지문과 같거나, 직속과 관찰 범위가 같고 하위 변경의 영향이 없다고 확인되었는지 본다 (설계 5.5). */
    private boolean isUnchangedSinceReview(AnalysisResult r) {
        TargetObservation o = s.observations().get(r.targetId());
        String metadataHash = input.unaffectedTargetIds().contains(r.targetId())
                ? o.metadataHash() : r.lastValidatedMetadataHash();
        return SourceValidity.matches(o, metadataHash, r.lastValidatedDirectHash(), r.lastValidatedCoverageHash());
    }

    // ---- 그룹 ----------------------------------------------------------------------------------------

    private void checkGrouping() {
        boolean nothingSubmitted = s.report() == null && s.groups().isEmpty();
        if (nothingSubmitted && confirmedResults.isEmpty()) {
            grouping = Grouping.NOT_REQUIRED;
        } else if (!isReportConsistent()) {
            grouping = Grouping.INCOMPLETE;
        } else {
            grouping = Grouping.COMPLETED;
            s.reportGroupIds().forEach(id -> planGroup(s.groups().get(id)));
        }
        if (grouping == Grouping.COMPLETED) {
            removeAbsentMembers();
        }
        query.findMembersByTarget(retired).forEach(removedMembers::add);
    }

    /** 최신 세대의 보고가 유효하고, 검토 목록과 제출된 그룹이 서로 맞는지 대조한다. */
    private boolean isReportConsistent() {
        if (s.report() == null || s.report().validationStatus() == ReportValidationStatus.FAILED
                || s.report().validationStatus() == ReportValidationStatus.INVALIDATED) {
            return false;
        }
        List<TempGroup> listed = s.reportGroupIds().stream().map(s.groups()::get).toList();
        boolean allSubmittedListed = s.groups().values().stream()
                .filter(g -> g.groupingRevision() == s.request().groupingRevision())
                .filter(g -> g.reviewStatus() == SubmissionReviewStatus.VALID).allMatch(listed::contains);
        boolean onePerProgram = listed.stream().map(TempGroup::programId).distinct().count() == listed.size();
        Set<Long> grouped = s.reportGroupIds().stream().flatMap(id -> s.groupMembers().get(id).stream())
                .map(TempGroupMember::targetId).collect(Collectors.toSet());
        Map<Long, Boolean> reviewed = s.reportTargets().stream()
                .collect(Collectors.toMap(GroupingReportTarget::targetId, GroupingReportTarget::ungrouped));
        return allSubmittedListed && onePerProgram && reviewed.keySet().containsAll(grouped)
                && reviewed.entrySet().stream().allMatch(e -> e.getValue() != grouped.contains(e.getKey()))
                && reviewed.keySet().containsAll(confirmedResults);
    }

    private void planGroup(TempGroup group) {
        List<TempGroupMember> submitted = s.groupMembers().get(group.id());
        List<EvidenceRef> evidence = s.groupEvidence().get(group.id());
        boolean valid = group.reviewStatus() == SubmissionReviewStatus.VALID && !submitted.isEmpty()
                && !group.reasoning().isBlank() && isSupported(evidence);
        for (TempGroupMember m : submitted) {
            ProgramMember key = new ProgramMember(group.programId(), m.targetId());
            boolean needsReview = m.reanalysisRequired() || s.requestTargets().get(m.targetId()).reanalysisRequired()
                    || exclusions.get(m.targetId()) == ExclusionReason.REVIEW_REQUIRED;
            if (valid && !needsReview && isUsable(m.targetId())) {
                members.put(key, new MemberPlan(
                        new ProgramTarget(group.programId(), m.targetId(), group.reasoning(), LinkValidity.VALID),
                        m.roles().stream().sorted().toList(), evidence));
                continue;
            }
            grouping = Grouping.INCOMPLETE;
            boolean reviewed = needsReview || group.reviewStatus() != SubmissionReviewStatus.VALID;
            if (reviewed && observed.contains(m.targetId()) && isPreviousMember(key)) {
                reviewMembers.add(key);
            }
        }
    }

    private boolean isPreviousMember(ProgramMember key) {
        return s.previousMembers().stream()
                .anyMatch(m -> m.programId() == key.programId() && m.targetId() == key.targetId());
    }

    /** 관계가 없다고 확인되고 이번 보고에서도 검토된 구성원만 제거한다. 목록에 없다는 이유만으로는 제거하지 않는다. */
    private void removeAbsentMembers() {
        Set<Long> reviewed = s.reportTargets().stream().map(GroupingReportTarget::targetId).collect(Collectors.toSet());
        input.absentMembers().stream()
                .filter(m -> isPreviousMember(m) && reviewed.contains(m.targetId()) && isUsable(m.targetId()))
                .filter(m -> !members.containsKey(m))
                .sorted(Comparator.comparingLong(ProgramMember::programId).thenComparingLong(ProgramMember::targetId))
                .forEach(removedMembers::add);
    }

    private void findMembersToReview() {
        reviewMembers.addAll(query.findMembersByEvidence(changedEvidence));
        reviewMembers.removeAll(members.keySet());
        reviewMembers.removeAll(removedMembers);
    }

    /**
     * 근거나 구성이 바뀐 그룹의 기존 판단을 재검토 대상으로 표시한다. 이번 요청에서 새로 확정한 판단은 제외한다.
     *
     * <p>이번 요청의 범위 밖에 있는 구성원도 표시하므로, 나중에 그 구성원을 포함하는 요청에서 다시 분석된다.
     * 공용 구성원의 다른 그룹으로는 확장하지 않는다 (Q18).
     */
    private void reviewAffectedGroups() {
        Set<ProgramMember> affected = new LinkedHashSet<>(
                query.findMembersByTarget(query.findResultTargetIdsByEvidence(changedEvidence)));
        affected.addAll(query.findMembersByEvidence(changedEvidence));
        affected.addAll(removedMembers);
        members.keySet().stream().filter(m -> !isPreviousMember(m)).forEach(affected::add);
        // 이전 요청에서 재검토 필요로 표시한 그룹은 이번에 다시 확정한 구성원을 빼고도 남아 있으면 계속 재검토 대상이다.
        Set<Long> related = s.previousMembers().stream().map(ProgramTarget::programId).collect(Collectors.toSet());
        query.findMembersNeedingReview(related).stream().filter(m -> !members.containsKey(m)).forEach(affected::add);

        Set<Long> programs = affected.stream().map(ProgramMember::programId).collect(Collectors.toSet());
        for (long id : query.findJudgedMembers(programs)) {
            if (!confirmedResults.contains(id) && !retired.contains(id)) {
                resultValidity.put(id, ResultValidity.NEEDS_REVIEW);
                revalidated.remove(id);
            }
        }
    }

    // ---- 반영 내용 -------------------------------------------------------------------------------------

    /** 실제로 확정할 판단과 그룹이 사용하는 근거와 관계만 모은다 (Q23). */
    private void collectUsedEvidence() {
        confirmedResults.forEach(id -> collect(s.resultEvidence().get(s.results().get(id).id())));
        members.values().forEach(m -> collect(m.evidence()));
    }

    private void collect(List<EvidenceRef> refs) {
        for (EvidenceRef ref : refs) {
            TempEvidence e = ref.tempEvidenceId() == null ? null : s.evidence().get(ref.tempEvidenceId());
            if (e == null || usedEvidence.putIfAbsent(e.id(), e) != null || e.sourceTempRelationshipId() == null) {
                continue;
            }
            TempRelationship r = s.relationships().get(e.sourceTempRelationshipId());
            List<EvidenceRef> evidence = s.relationshipEvidence().get(r.id());
            usedRelationships.put(r.id(), new RelationshipPlan(r.relationshipKey(), r.relationshipType(), r.reasoning(),
                    s.relationshipMembers().get(r.id()), evidence));
            collect(evidence);
        }
    }

    /** 부모가 비어 있는 승격 대상의 부모와, 새로 승격한 폴더 바로 아래에 있던 기존 확정 대상의 부모를 찾는다. */
    private Map<Long, Long> parentLinks() {
        Map<String, Long> promotedFolders = promotedTargets.stream().map(s.targets()::get)
                .filter(t -> t.type() == TargetType.DIRECTORY).collect(Collectors.toMap(Target::absolutePath, Target::id));
        Map<String, Optional<Long>> confirmedFolders = new HashMap<>();
        Map<Long, Long> links = new TreeMap<>();
        for (long id : promotedTargets) {
            Target target = s.targets().get(id);
            String parentPath = Paths.parent(target.absolutePath());
            if (target.parentId() != null || parentPath == null) {
                continue;
            }
            Long parentId = promotedFolders.get(parentPath);
            if (parentId == null) {
                parentId = confirmedFolders.computeIfAbsent(parentPath, this::findConfirmedFolder).orElse(null);
            }
            if (parentId != null) {
                links.put(id, parentId);
            }
        }
        if (!promotedFolders.isEmpty()) {
            for (Target orphan : query.findConfirmedWithoutParent()) {
                Long parentId = promotedFolders.get(Paths.parent(orphan.absolutePath()));
                if (parentId != null && !retired.contains(orphan.id())) {
                    links.put(orphan.id(), parentId);
                }
            }
        }
        return links;
    }

    private Optional<Long> findConfirmedFolder(String path) {
        return targetRepository.findConfirmedByPath(path)
                .filter(t -> t.type() == TargetType.DIRECTORY && !retired.contains(t.id())).map(Target::id);
    }

    private Set<Long> promotedPrograms() {
        Set<Long> needed = new TreeSet<>();
        members.keySet().forEach(m -> needed.add(m.programId()));
        usedEvidence.values().stream().map(TempEvidence::sourceProgramId).filter(Objects::nonNull).forEach(needed::add);
        s.programObservations().stream()
                .filter(o -> SourceValidity.isObserved(o) && o.installationStatus() == InstallationStatus.INSTALLED)
                .forEach(o -> needed.add(o.programId()));
        needed.removeIf(id -> !s.programs().containsKey(id)
                || s.programs().get(id).registrationStatus() != RegistrationStatus.PROVISIONAL);
        return needed;
    }

    private List<TargetMetadata> targetMetadata() {
        return observed.stream().filter(this::isUsable).map(s.observations()::get).filter(o -> !losesFingerprint(o))
                .map(o -> new TargetMetadata(o.targetId(), o.modifiedAt(), o.protectionStatus(), o.collectedAt(),
                        o.excludedProtectedCount(), o.coverageHash(), o.metadataHash(), o.sizeBytes(),
                        o.directMetadataHash(), o.coverageStatus()))
                .toList();
    }

    /** 이전에는 끝까지 조회했지만 이번에는 조회하지 못한 보호 대상이면 확정된 지문을 유지한다. */
    private boolean losesFingerprint(TargetObservation o) {
        TargetMetadata before = s.metadata().get(o.targetId());
        return o.metadataHash() == null && before != null && before.metadataHash() != null;
    }

    private List<ProgramMetadata> programMetadata(Set<Long> promotedPrograms) {
        return s.programObservations().stream().filter(SourceValidity::isObserved)
                .filter(o -> promotedPrograms.contains(o.programId())
                        || s.programs().get(o.programId()).registrationStatus() == RegistrationStatus.CONFIRMED)
                .map(o -> new ProgramMetadata(o.programId(), o.version(), o.installLocation(), o.installationStatus(),
                        o.collectedAt(), o.registrations()))
                .toList();
    }

    private ResultPlan resultPlan(long targetId, ReclaimableCalculator calculator) {
        TempAnalysisResult r = s.results().get(targetId);
        return new ResultPlan(new AnalysisResult(null, targetId, r.purpose(), r.decisionStatus(), r.confirmedFacts(),
                r.inference(), r.analysisScope(), r.analyzedAt(), r.analyzedMetadataHash(), r.analyzedDirectHash(),
                r.analyzedCoverageHash(), ResultValidity.VALID, r.analyzedMetadataHash(), r.analyzedDirectHash(),
                r.analyzedCoverageHash(), endedAt, calculator.reclaimableBytes(targetId)),
                s.resultEvidence().get(r.id()));
    }

    private Revalidation revalidation(long targetId, ReclaimableCalculator calculator) {
        TargetObservation o = s.observations().get(targetId);
        return new Revalidation(targetId, o.metadataHash(), o.directMetadataHash(), o.coverageHash(),
                calculator.reclaimableBytes(targetId));
    }

    private ReclaimableCalculator calculator() {
        List<ReclaimableCalculator.Item> items = new ArrayList<>();
        for (Target target : s.targets().values()) {
            long id = target.id();
            TargetObservation o = s.observations().get(id);
            boolean judged = s.results().containsKey(id) || s.previousResults().containsKey(id);
            boolean guarded = o != null && o.protectionStatus() != ProtectionStatus.GENERAL;
            if (deleted.contains(id) || pathConflicts.contains(id) || !judged && !guarded) {
                continue;
            }
            DecisionStatus decision = confirmedResults.contains(id) ? s.results().get(id).decisionStatus()
                    : revalidated.contains(id) ? s.previousResults().get(id).decisionStatus() : null;
            Long size = observed.contains(id) && o.isSizeComplete() ? o.sizeBytes() : null;
            boolean blocked = guarded && (o.protectionStatus() == ProtectionStatus.PROTECTED || isReclaimable(decision));
            items.add(new ReclaimableCalculator.Item(id, target.absolutePath(), size, blocked ? null : decision));
        }
        query.findJudgedTargetsOutside(s.request().id()).stream().filter(t -> !retired.contains(t.id()))
                .forEach(t -> items.add(new ReclaimableCalculator.Item(t.id(), t.absolutePath(), null, null)));
        return new ReclaimableCalculator(items);
    }

    // ---- 완료 유형과 표시용 결과 ---------------------------------------------------------------------------

    private boolean isPartial() {
        return input.limitReached() || grouping == Grouping.INCOMPLETE
                || exclusions.values().stream().anyMatch(reason -> reason != ExclusionReason.PREVIOUS_KEPT)
                || s.requestTargets().values().stream().filter(t -> !deleted.contains(t.targetId())).anyMatch(this::isIncomplete);
    }

    /**
     * 분석이 필요했지만 끝내지 못한 대상인지 확인한다. 묶음에 배정하지 않은 PENDING 대상과, 정리 후보 분석에서 제외하는
     * 시스템 보호 대상은 정상적으로 제외된 것이다 (FR-04, FR-07).
     */
    private boolean isIncomplete(RequestTarget t) {
        boolean assignedButUnfinished = s.batchTargetIds().contains(t.targetId())
                && (t.analysisStatus() != TargetAnalysisStatus.COMPLETED || !s.results().containsKey(t.targetId()));
        return !observed.contains(t.targetId()) || t.reanalysisRequired() || assignedButUnfinished
                || t.analysisStatus() == TargetAnalysisStatus.PARTIALLY_MISSING
                || t.analysisStatus() == TargetAnalysisStatus.ANALYZING
                || t.analysisStatus() == TargetAnalysisStatus.NOT_ANALYZED
                        && s.observations().get(t.targetId()).protectionStatus() != ProtectionStatus.PROTECTED;
    }

    private RequestResultView view(Completion completion, boolean applying, String message,
            ReclaimableCalculator calculator) {
        List<TargetView> targets = s.requestTargets().values().stream()
                .map(t -> targetView(t, applying, calculator)).toList();
        return new RequestResultView(s.request().id(), completion, Storage.NOT_APPLIED, false, message, endedAt, grouping,
                targets, groupViews(applying), calculator.total(DecisionStatus.CANDIDATE),
                calculator.total(DecisionStatus.PROGRAM_REMOVAL_ONLY));
    }

    private TargetView targetView(RequestTarget state, boolean applying, ReclaimableCalculator calculator) {
        long id = state.targetId();
        Target target = s.targets().get(id);
        TargetObservation o = s.observations().get(id);
        TempAnalysisResult r = s.results().get(id);
        AnalysisResult before = s.previousResults().get(id);
        JudgementView current = r == null ? null : new JudgementView(r.decisionStatus(), r.purpose(), r.confirmedFacts(),
                r.inference(), r.analysisScope(), r.analyzedAt(), null,
                confirmedResults.contains(id) ? calculator.reclaimableBytes(id) : null,
                evidenceViews(s.resultEvidence().getOrDefault(r.id(), List.of())));
        JudgementView previous = before == null || applying && confirmedResults.contains(id) ? null
                : new JudgementView(before.decisionStatus(), before.purpose(), before.confirmedFacts(), before.inference(),
                        before.analysisScope(), before.analyzedAt(), applying ? validityAfter(before) : before.validityStatus(),
                        revalidated.contains(id) ? calculator.reclaimableBytes(id) : null,
                        evidenceViews(confirmedRefs(query.findResultEvidenceIds(before.id()))));
        boolean isDeleted = deleted.contains(id);
        return new TargetView(id, target.absolutePath(), target.type(), o == null ? null : o.sizeBytes(),
                o != null && o.sizeBytes() != null && (o.isSizePartial() || !observed.contains(id)),
                o != null && o.protectionStatus() == ProtectionStatus.PROTECTED, isDeleted,
                !isDeleted && !observed.contains(id), state.scopeType() == RequestScope.APPROVED_EXPANSION,
                state.analysisStatus(), current, previous, exclusions.get(id));
    }

    private ResultValidity validityAfter(AnalysisResult before) {
        return revalidated.contains(before.targetId()) ? ResultValidity.VALID
                : resultValidity.getOrDefault(before.targetId(), before.validityStatus());
    }

    private List<EvidenceView> evidenceViews(List<EvidenceRef> refs) {
        return refs.stream().map(ref -> {
            if (ref.evidenceId() == null) {
                TempEvidence e = s.evidence().get(ref.tempEvidenceId());
                return new EvidenceView(e.type(), e.source(), e.content());
            }
            Evidence e = query.findEvidence(ref.evidenceId()).orElseThrow();
            return new EvidenceView(e.type(), e.source(), e.content());
        }).toList();
    }

    /** 프로그램마다 가장 최근 세대의 유효한 그룹을 표시한다. 그룹화 미완료여도 검증된 그룹은 화면에 제공한다. */
    private List<GroupView> groupViews(boolean applying) {
        Map<Long, TempGroup> latest = new TreeMap<>();
        s.groups().values().stream().filter(g -> g.reviewStatus() == SubmissionReviewStatus.VALID)
                .forEach(g -> latest.merge(g.programId(), g, (a, b) -> a.groupingRevision() > b.groupingRevision() ? a : b));
        return latest.values().stream().map(g -> {
            List<Long> ids = s.groupMembers().get(g.id()).stream().map(TempGroupMember::targetId).toList();
            boolean confirmed = applying && ids.stream()
                    .anyMatch(id -> members.containsKey(new ProgramMember(g.programId(), id)));
            return new GroupView(g.programId(), s.programs().get(g.programId()).name(), ids, confirmed);
        }).toList();
    }
}
