package com.aiagent.mcpserver.tool;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.aiagent.core.model.BatchStage;
import com.aiagent.core.model.DecisionStatus;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.GroupingReportTarget;
import com.aiagent.core.model.Program;
import com.aiagent.core.model.ProgramTargetRole;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.RequestTarget;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.TargetAnalysisStatus;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TempAnalysisResult;
import com.aiagent.core.model.TempGroup;
import com.aiagent.core.model.TempGroupMember;
import com.aiagent.core.repository.ProgramRepository;
import com.aiagent.core.repository.RequestTargetRepository;
import com.aiagent.core.repository.TempEvidenceRepository;
import com.aiagent.core.repository.TempSubmissionQueryRepository;
import com.aiagent.mcpserver.repository.BatchAssignmentRepository;
import com.aiagent.mcpserver.repository.TempSubmissionRepository;
import com.aiagent.mcpserver.tool.TargetAccess.Allowed;
import com.aiagent.mcpserver.tool.ToolGuard.Submission;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 판단, 관계, 그룹, 그룹화 완료 보고를 현재 요청의 임시 저장소에 제출하는 도구. 확정 데이터는 application만 바꿀 수 있다.
 *
 * <p>요청과 묶음은 서버가 정하고, 용량과 지문은 수집한 값에서 가져온다. 에이전트가 전달한 값으로 바꿀 수 없다.
 */
@Component
class SubmissionTools {

    private static final String SUBMIT_RESULT = "submit_analysis_result";
    private static final String SUBMIT_RELATIONSHIP = "submit_relationship";
    private static final String SUBMIT_GROUP = "submit_group";
    private static final String COMPLETE_GROUPING = "complete_grouping";
    private static final int MAX_TEXT = 4000;
    private static final int MAX_EVIDENCE = 50;
    private static final int MAX_RELATIONSHIP_MEMBERS = 50;
    private static final int MAX_GROUP_MEMBERS = 200;
    private static final int MAX_REPORT_TARGETS = 2000;
    /** 오류 메시지에 표시할 최대 ID 수 */
    private static final int MAX_SHOWN = 20;

    public record RelatedTarget(Long targetId, String role) {
    }

    public record GroupMember(Long targetId, List<ProgramTargetRole> roles) {
    }

    /**
     * 임시 기록이 끝난 제출. 최종 확정을 뜻하지 않는다.
     *
     * @param id 결과, 관계, 그룹 또는 완료 보고의 ID
     * @param duplicate 이미 처리한 제출의 재시도여서 새로 기록하지 않았으면 true
     * @param evidenceId 제출한 관계를 다른 제출의 근거로 사용할 때의 근거 ID. 관계가 아니면 null
     */
    public record Submitted(long id, boolean duplicate, String evidenceId) {
    }

    private final ToolGuard guard;
    private final TargetAccess access;
    private final SubmittedEvidence submittedEvidence;
    private final GroupEvidence groupEvidence;
    private final TempSubmissionRepository submissions;
    private final TempSubmissionQueryRepository queries;
    private final BatchAssignmentRepository assignments;
    private final RequestTargetRepository requestTargets;
    private final ProgramRepository programs;
    private final TempEvidenceRepository tempEvidence;
    private final EvidenceWriter evidenceWriter;

    SubmissionTools(ToolGuard guard, TargetAccess access, SubmittedEvidence submittedEvidence, GroupEvidence groupEvidence,
            TempSubmissionRepository submissions, TempSubmissionQueryRepository queries,
            BatchAssignmentRepository assignments, RequestTargetRepository requestTargets, ProgramRepository programs,
            TempEvidenceRepository tempEvidence, EvidenceWriter evidenceWriter) {
        this.guard = guard;
        this.access = access;
        this.submittedEvidence = submittedEvidence;
        this.groupEvidence = groupEvidence;
        this.submissions = submissions;
        this.queries = queries;
        this.assignments = assignments;
        this.requestTargets = requestTargets;
        this.programs = programs;
        this.tempEvidence = tempEvidence;
        this.evidenceWriter = evidenceWriter;
    }

    // ---- 분석 결과 ----

    @Tool(name = SUBMIT_RESULT, description = """
            현재 묶음에 배정된 대상 하나의 판단을 제출한다. 대상의 판단이 끝날 때마다 바로 제출한다. 결과 ID를 반환한다.
            도구로 확인한 사실은 confirmedFacts에, 그 사실에서 추론한 내용은 inference에 나누어 적는다. 추측을 사실로 적지 않는다.
            CANDIDATE와 PROGRAM_REMOVAL_ONLY에는 get_metadata 등으로 이 대상을 직접 조회한 근거가 있어야 한다.
            EVIDENCE_OUTDATED이면 다시 조회해 새 근거(T-)로 제출한다. 근거가 부족하면 ON_HOLD로 제출하고 inference에 보류한 이유를 적는다. 용량은 서버가 계산하므로 제출하지 않는다.
            응답을 받지 못했으면 같은 submissionId와 내용으로 다시 호출하고, 내용을 바꾸려면 새 submissionId를 사용한다.
            임시로 기록될 뿐 최종 확정이 아니다.""")
    public ToolResponse<Submitted> submitAnalysisResult(
            @ToolParam(description = "이 제출을 구분하는 ID. 영문자, 숫자, -, _ 64자 이하") String submissionId,
            @ToolParam(description = "대상 ID") Long targetId,
            @ToolParam(description = "CANDIDATE(정리 후보), NOT_CANDIDATE(후보 아님), ON_HOLD(판단 보류), "
                    + "PROGRAM_REMOVAL_ONLY(프로그램 제거로만 정리 가능)") DecisionStatus decision,
            @ToolParam(description = "데이터의 용도") String purpose,
            @ToolParam(description = "도구로 확인한 사실") String confirmedFacts,
            @ToolParam(description = "사실에서 추론한 내용과 판단 이유") String inference,
            @ToolParam(description = "실제로 확인한 범위와 확인하지 못한 부분") String analysisScope,
            @ToolParam(description = "사용한 근거 ID 목록(T- 또는 C-). 하나 이상은 이 대상에 대한 것이어야 하며, C-는 이번에도 바뀌지 않은 "
                    + "것만 사용할 수 있다") List<String> evidenceIds) {
        return guard.submit(SUBMIT_RESULT, () -> {
            requireInput(targetId != null && decision != null, "대상 ID와 판단이 필요합니다.");
            requireText(purpose, confirmedFacts, inference, analysisScope);
            List<EvidenceRef> refs = parseEvidence(evidenceIds);
            return new Submission<>(requireId(submissionId),
                    hash(targetId, decision, purpose, confirmedFacts, inference, analysisScope, refs),
                    EnumSet.of(BatchStage.BATCH_ANALYSIS, BatchStage.REANALYSIS), List.of(targetId), false,
                    call -> saveResult(call, submissionId, targetId, decision, purpose, confirmedFacts, inference,
                            analysisScope, refs),
                    outcome -> new Submitted(outcome.resultId(), outcome.duplicate(), null));
        });
    }

    private long saveResult(ToolCall call, String submissionId, long targetId, DecisionStatus decision, String purpose,
            String confirmedFacts, String inference, String analysisScope, List<EvidenceRef> refs) {
        long requestId = call.request().id();
        Allowed target = access.require(call.request(), targetId);
        requireAssigned(call, targetId);
        call.requireBudget(targetId);
        TargetObservation o = target.observation();
        if (o == null) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "수집한 정보가 없는 대상은 판단할 수 없습니다.");
        }
        boolean reclaimable = decision == DecisionStatus.CANDIDATE || decision == DecisionStatus.PROGRAM_REMOVAL_ONLY;
        if (reclaimable && (target.protection() != ProtectionStatus.GENERAL
                || o.protectionStatus() != ProtectionStatus.GENERAL || o.containsGuarded())) {
            throw new ToolException(ToolErrorCode.PROTECTED, "보호 대상이 포함되었거나 보호 여부를 알 수 없어 정리 후보로 제출할 수 없습니다.");
        }
        submittedEvidence.require(requestId, refs, Set.of(targetId), null);
        if (reclaimable) {
            submittedEvidence.requireOwnObservation(requestId, refs, o);
        }

        long id = submissions.saveResult(new TempAnalysisResult(null, requestId, call.batch().id(), targetId, submissionId,
                purpose, decision, confirmedFacts, inference, analysisScope, Instant.now(), null, o.metadataHash(),
                o.directMetadataHash(), o.coverageHash(), reclaimable && o.isSizeComplete() ? o.sizeBytes() : null), refs);
        // 끝까지 조회하지 못한 대상은 확정되지 않으므로 그 이유를 남겨 둔다.
        requestTargets.updateAnalysisStatus(requestId, targetId, TargetAnalysisStatus.COMPLETED,
                o.scanStatus() == ScanStatus.SUCCESS ? null : target.scope().failureReason());
        requestTargets.updateReanalysisRequired(requestId, targetId, false);
        return id;
    }

    // ---- 관계 ----

    @Tool(name = SUBMIT_RELATIONSHIP, description = """
            이번 요청의 대상 사이에서 확인한 관계를 제출한다. 관계 ID와, 이 관계를 다른 판단이나 그룹의 근거로 사용할 근거 ID를 반환한다.
            같은 대상과 역할의 관계를 다시 제출하면 이전 내용을 대체하며, 이전 관계를 근거로 사용한 판단과 그룹은 재검토 대상이 된다.
            관계를 제출해도 새로운 대상에 접근할 수 있게 되지는 않는다. 응답을 받지 못했으면 같은 submissionId와 내용으로 다시 호출한다.""")
    public ToolResponse<Submitted> submitRelationship(
            @ToolParam(description = "이 제출을 구분하는 ID. 영문자, 숫자, -, _ 64자 이하") String submissionId,
            @ToolParam(description = "관계 유형. 영문 대문자와 _로 적는다. 예: CACHE_OF, SHARED_DATA") String relationshipType,
            @ToolParam(description = "관계에 참여한 대상 ID와 역할(2~50개). 역할은 영문 대문자와 _로 적는다. 예: OWNER, CACHE")
            List<RelatedTarget> members,
            @ToolParam(description = "확인한 사실과 추론을 구분해 적은 판단 근거") String reasoning,
            @ToolParam(description = "사용한 근거 ID 목록(T- 또는 C-)") List<String> evidenceIds) {
        return guard.submit(SUBMIT_RELATIONSHIP, () -> {
            String type = requireCode(relationshipType);
            requireInput(members != null && members.size() <= MAX_RELATIONSHIP_MEMBERS
                    && members.stream().allMatch(m -> m != null && m.targetId() != null), "참여 대상을 확인하세요.");
            List<RelationshipMember> participants = members.stream()
                    .map(m -> new RelationshipMember(m.targetId(), requireCode(m.role()))).distinct()
                    .sorted(Comparator.comparingLong(RelationshipMember::targetId).thenComparing(RelationshipMember::role))
                    .toList();
            Set<Long> targetIds = participants.stream().map(RelationshipMember::targetId).collect(Collectors.toSet());
            requireInput(targetIds.size() >= 2, "관계에는 서로 다른 대상이 2개 이상 필요합니다.");
            requireText(reasoning);
            List<EvidenceRef> refs = parseEvidence(evidenceIds);
            return new Submission<>(requireId(submissionId), hash(type, participants, reasoning, refs),
                    EnumSet.allOf(BatchStage.class), List.of(), true,
                    call -> saveRelationship(call, submissionId, type, participants, targetIds, reasoning, refs),
                    outcome -> new Submitted(outcome.resultId(), outcome.duplicate(), relationshipEvidence(outcome.resultId())));
        });
    }

    private long saveRelationship(ToolCall call, String submissionId, String type, List<RelationshipMember> members,
            Set<Long> targetIds, String reasoning, List<EvidenceRef> refs) {
        long requestId = call.request().id();
        targetIds.forEach(id -> access.require(call.request(), id));
        if (call.batch().stage() != BatchStage.GROUPING && targetIds.stream().noneMatch(id -> isAssigned(call, id))) {
            throw new ToolException(ToolErrorCode.NOT_ALLOWED, "현재 묶음의 대상이 하나 이상 참여해야 합니다.");
        }
        submittedEvidence.require(requestId, refs, targetIds, null);
        // 역할과 참여 대상이 같으면 같은 관계이다. 유형이나 이유가 바뀌면 기존 관계의 내용이 바뀐 것으로 본다.
        String key = members.stream().map(m -> m.role() + ":" + m.targetId()).sorted().collect(Collectors.joining("|"));
        submittedEvidence.requireNotCircular(requestId, key, refs);

        long id = submissions.saveRelationship(requestId, call.batch().id(), submissionId, key, type, reasoning, members, refs);
        evidenceWriter.ofRelationship(requestId, id, SUBMIT_RELATIONSHIP, "관계 유형=" + type + ", 참여 대상=" + key);
        return id;
    }

    private String relationshipEvidence(long relationshipId) {
        return tempEvidence.findByRelationship(guard.requestId(), relationshipId)
                .map(e -> EvidenceWriter.format(EvidenceRef.temporary(e.id()))).orElse(null);
    }

    // ---- 그룹 ----

    @Tool(name = SUBMIT_GROUP, description = """
            그룹화 단계에서 같은 프로그램에 속한 대상의 그룹을 하나씩 제출한다. 그룹 ID를 반환한다. 이름이 비슷하다는 이유만으로 묶지 않는다.
            이번 요청에서 설치 정보를 확인한 프로그램만 사용할 수 있다. 대상의 근거만으로는 묶을 수 없으며, 프로그램의 근거와 함께
            구성원마다 프로그램과 이어지는 근거(find_related_paths의 근거나 관계)가 필요하다. 이전에 확정한 그룹은 제출하지 않아도 유지된다.
            분석을 마친 대상이나 분석이 필요 없던 대상만 포함할 수 있다. 같은 프로그램의 그룹을 다시 제출하면 이전 내용을 대체한다.
            이 그룹 때문에 이전 판단이 달라질 수 있는 대상은 reanalysisTargetIds에 적는다. 그 대상은 다시 분석할 때까지 확정되지 않는다.
            응답을 받지 못했으면 같은 submissionId와 내용으로 다시 호출한다.""")
    public ToolResponse<Submitted> submitGroup(
            @ToolParam(description = "이 제출을 구분하는 ID. 영문자, 숫자, -, _ 64자 이하") String submissionId,
            @ToolParam(description = "프로그램 ID") Long programId,
            @ToolParam(description = "구성원의 대상 ID와 역할(MAIN 본체, CACHE 캐시, CONFIG 설정, SHARED 공용)") List<GroupMember> members,
            @ToolParam(description = "확인한 사실과 추론을 구분해 적은 판단 근거") String reasoning,
            @ToolParam(description = "사용한 근거 ID 목록(T- 또는 C-)") List<String> evidenceIds,
            @ToolParam(description = "다시 분석해야 하는 대상 ID 목록. 없으면 빈 목록") List<Long> reanalysisTargetIds) {
        return guard.submit(SUBMIT_GROUP, () -> {
            requireInput(programId != null && members != null && !members.isEmpty() && members.size() <= MAX_GROUP_MEMBERS
                    && members.stream().allMatch(m -> m != null && m.targetId() != null && m.roles() != null
                            && !m.roles().isEmpty() && m.roles().stream().allMatch(Objects::nonNull)),
                    "프로그램 ID와 역할이 있는 구성원(1~" + MAX_GROUP_MEMBERS + "개)이 필요합니다.");
            Set<Long> memberIds = members.stream().map(GroupMember::targetId).collect(Collectors.toCollection(TreeSet::new));
            requireInput(memberIds.size() == members.size(), "같은 대상을 두 번 이상 포함할 수 없습니다.");
            Set<Long> reanalysis = ids(reanalysisTargetIds, MAX_GROUP_MEMBERS);
            requireText(reasoning);
            List<EvidenceRef> refs = parseEvidence(evidenceIds);
            List<TempGroupMember> saved = members.stream().sorted(Comparator.comparingLong(GroupMember::targetId))
                    .map(m -> new TempGroupMember(m.targetId(), reanalysis.contains(m.targetId()),
                            EnumSet.copyOf(m.roles()))).toList();
            return new Submission<>(requireId(submissionId), hash(programId, saved, reasoning, refs, reanalysis),
                    EnumSet.of(BatchStage.GROUPING), List.of(), true,
                    call -> saveGroup(call, submissionId, programId, saved, memberIds, reasoning, refs, reanalysis),
                    outcome -> new Submitted(outcome.resultId(), outcome.duplicate(), null));
        });
    }

    private long saveGroup(ToolCall call, String submissionId, long programId, List<TempGroupMember> members,
            Set<Long> memberIds, String reasoning, List<EvidenceRef> refs, Set<Long> reanalysis) {
        long requestId = call.request().id();
        Program program = programs.findVisible(requestId, programId).orElseThrow(() -> new ToolException(
                ToolErrorCode.NOT_ALLOWED, "이번 요청에서 사용할 수 없는 프로그램입니다."));
        requireAnalyzed(call, memberIds);
        submittedEvidence.require(requestId, refs, memberIds, programId);
        groupEvidence.require(requestId, program, refs, memberIds);
        for (long targetId : reanalysis) {
            access.require(call.request(), targetId);
            requireAffected(requestId, targetId, memberIds, programId);
        }

        long id = submissions.saveGroup(requestId, call.batch().id(), submissionId, programId, reasoning, members, refs);
        for (long targetId : reanalysis) {
            submissions.markResultForReview(requestId, targetId);
            requestTargets.updateReanalysisRequired(requestId, targetId, true);
        }
        return id;
    }

    /** 재검토를 요청한 대상이 구성원이거나, 그 판단의 근거가 그룹의 대상이나 프로그램에서 나왔는지 확인한다. */
    private void requireAffected(long requestId, long targetId, Set<Long> memberIds, long programId) {
        TempAnalysisResult result = queries.findResultByTarget(requestId, targetId).orElseThrow(() -> new ToolException(
                ToolErrorCode.INVALID_INPUT, "제출된 판단이 없어 재검토할 수 없는 대상입니다: " + targetId));
        if (!memberIds.contains(targetId) && queries.findResultEvidence(requestId, result.id()).stream()
                .noneMatch(ref -> submittedEvidence.concerns(requestId, ref, memberIds, programId))) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "이 그룹의 영향을 받는다는 근거가 없는 대상입니다: " + targetId);
        }
    }

    // ---- 그룹화 완료 보고 ----

    @Tool(name = COMPLETE_GROUPING, description = """
            모든 그룹을 제출한 뒤 그룹화 완료를 한 번 보고한다. 그룹이 없어도 보고해야 한다. 완료 보고 ID를 반환한다.
            판단을 제출한 모든 대상을 reviewedTargetIds에 넣고, 그중 어느 그룹에도 속하지 않는 대상을 ungroupedTargetIds에 넣는다.
            groupIds에는 이번에 제출한 모든 그룹을 넣는다. 보고한 뒤 그룹을 바꾸면 다시 보고해야 한다.
            검토 대상은 get_analysis_context의 REVIEW_TARGETS로 확인한다. 보고해도 요청이 끝나거나 결과가 확정되지는 않는다.""")
    public ToolResponse<Submitted> completeGrouping(
            @ToolParam(description = "이 제출을 구분하는 ID. 영문자, 숫자, -, _ 64자 이하") String submissionId,
            @ToolParam(description = "검토한 대상 ID 목록") List<Long> reviewedTargetIds,
            @ToolParam(description = "그룹에 속하지 않는 대상 ID 목록. 없으면 빈 목록") List<Long> ungroupedTargetIds,
            @ToolParam(description = "제출한 그룹 ID 목록. 없으면 빈 목록") List<Long> groupIds) {
        return guard.submit(COMPLETE_GROUPING, () -> {
            Set<Long> reviewed = ids(reviewedTargetIds, MAX_REPORT_TARGETS);
            Set<Long> ungrouped = ids(ungroupedTargetIds, MAX_REPORT_TARGETS);
            Set<Long> groups = ids(groupIds, MAX_REPORT_TARGETS);
            return new Submission<>(requireId(submissionId), hash(reviewed, ungrouped, groups),
                    EnumSet.of(BatchStage.GROUPING), List.of(), false,
                    call -> saveReport(call, submissionId, reviewed, ungrouped, groups),
                    outcome -> new Submitted(outcome.resultId(), outcome.duplicate(), null));
        });
    }

    private long saveReport(ToolCall call, String submissionId, Set<Long> reviewed, Set<Long> ungrouped,
            Set<Long> groupIds) {
        long requestId = call.request().id();
        List<TempGroup> valid = queries.findValidGroups(requestId);
        requireNone(minus(groupIds, valid.stream().map(TempGroup::id).toList()), "제출되지 않았거나 재검토가 필요한 그룹입니다");
        requireNone(minus(valid.stream().filter(g -> g.groupingRevision() == call.request().groupingRevision())
                .map(TempGroup::id).toList(), groupIds), "보고에 빠진 그룹이 있습니다");
        List<TempGroup> listed = valid.stream().filter(g -> groupIds.contains(g.id())).toList();
        requireInput(listed.stream().map(TempGroup::programId).distinct().count() == listed.size(),
                "프로그램마다 그룹 하나만 보고할 수 있습니다.");

        Set<Long> grouped = listed.stream().flatMap(g -> queries.findGroupMembers(requestId, g.id()).stream())
                .map(TempGroupMember::targetId).collect(Collectors.toSet());
        requireNone(minus(ungrouped, reviewed), "검토 목록에 없는 미소속 대상입니다");
        requireNone(minus(grouped, reviewed), "그룹의 구성원이 검토 목록에 없습니다");
        requireNone(minus(ungrouped, minus(ungrouped, grouped)), "그룹에 속한 대상을 미소속으로 보고했습니다");
        requireNone(minus(minus(reviewed, grouped), ungrouped), "그룹에도 미소속 목록에도 없는 대상입니다");
        requireNone(minus(queries.findAnalyzedTargetIds(requestId), reviewed), "판단을 제출했지만 검토 목록에 없는 대상입니다");
        requireAnalyzed(call, reviewed);

        return submissions.saveReport(requestId, call.batch().id(), submissionId, Instant.now(),
                reviewed.stream().map(id -> new GroupingReportTarget(id, ungrouped.contains(id))).toList(),
                List.copyOf(groupIds));
    }

    // ---- 공통 검증 ----

    private boolean isAssigned(ToolCall call, long targetId) {
        return assignments.findBatchIds(call.request().id(), targetId).contains(call.batch().id());
    }

    private void requireAssigned(ToolCall call, long targetId) {
        if (!isAssigned(call, targetId)) {
            throw new ToolException(ToolErrorCode.NOT_ALLOWED, "현재 묶음에 배정된 대상이 아닙니다.");
        }
    }

    /** 접근할 수 있고, 분석이 필요했는데 끝나지 않은 대상이 아닌지 확인한다. 미분석 대상을 검토한 것으로 처리하지 않는다. */
    private void requireAnalyzed(ToolCall call, Collection<Long> targetIds) {
        long requestId = call.request().id();
        Set<Long> unfinished = new TreeSet<>();
        for (long id : targetIds) {
            RequestTarget scope = access.require(call.request(), id).scope();
            boolean notNeeded = scope.analysisStatus() == TargetAnalysisStatus.PENDING
                    && assignments.findBatchIds(requestId, id).isEmpty();
            if (scope.analysisStatus() != TargetAnalysisStatus.COMPLETED && !notNeeded) {
                unfinished.add(id);
            }
        }
        requireNone(unfinished, "분석을 마치지 않은 대상입니다");
    }

    private static Set<Long> minus(Collection<Long> ids, Collection<Long> removed) {
        Set<Long> result = new TreeSet<>(ids);
        result.removeAll(new HashSet<>(removed));
        return result;
    }

    private static void requireNone(Set<Long> ids, String message) {
        requireInput(ids.isEmpty(), message + ": " + ids.stream().limit(MAX_SHOWN).toList()
                + (ids.size() > MAX_SHOWN ? " 외 " + (ids.size() - MAX_SHOWN) + "개" : ""));
    }

    private static void requireInput(boolean valid, String message) {
        if (!valid) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT, message);
        }
    }

    private static String requireId(String submissionId) {
        requireInput(submissionId != null && submissionId.matches("[A-Za-z0-9_-]{1,64}"),
                "submissionId는 영문자, 숫자, -, _로 된 64자 이하의 값이어야 합니다.");
        return submissionId;
    }

    private static String requireCode(String value) {
        requireInput(value != null && value.toUpperCase(Locale.ROOT).matches("[A-Z][A-Z0-9_]{0,49}"),
                "유형과 역할은 영문자, 숫자, _로 된 50자 이하의 값이어야 합니다.");
        return value.toUpperCase(Locale.ROOT);
    }

    private static void requireText(String... texts) {
        for (String text : texts) {
            requireInput(text != null && !text.isBlank() && text.length() <= MAX_TEXT,
                    "설명 항목은 비워 둘 수 없으며 각각 " + MAX_TEXT + "자 이하여야 합니다.");
        }
    }

    private static Set<Long> ids(List<Long> values, int max) {
        requireInput(values != null && values.size() <= max && values.stream().allMatch(Objects::nonNull),
                "ID 목록은 " + max + "개 이하여야 하며, 없으면 빈 목록을 전달합니다.");
        return new TreeSet<>(values);
    }

    private static List<EvidenceRef> parseEvidence(List<String> ids) {
        requireInput(ids != null && !ids.isEmpty() && ids.size() <= MAX_EVIDENCE,
                "근거 ID가 1개 이상 " + MAX_EVIDENCE + "개 이하로 필요합니다.");
        return ids.stream().distinct().sorted(Comparator.nullsFirst(Comparator.naturalOrder()))
                .map(id -> EvidenceWriter.parse(id).orElseThrow(() -> new ToolException(ToolErrorCode.INVALID_INPUT,
                        "근거 ID는 조회 결과에 있는 T-1 또는 C-1 형식이어야 합니다."))).toList();
    }

    /** 제출 내용의 지문. 항목의 경계가 달라지면 다른 값이 되도록 길이를 함께 넣는다. 목록은 미리 정렬해 순서의 영향을 없앤다. */
    private static String hash(Object... parts) {
        StringBuilder content = new StringBuilder();
        for (Object part : parts) {
            String text = String.valueOf(part);
            content.append(text.length()).append(':').append(text);
        }
        return EvidenceWriter.hash(content.toString());
    }
}
