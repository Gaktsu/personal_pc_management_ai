package com.aiagent.mcpserver.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.GroupingReportTarget;
import com.aiagent.core.model.ProgramTargetRole;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.TempAnalysisResult;
import com.aiagent.core.model.TempGroupMember;
import com.aiagent.core.model.TempRelationship;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.ProgramRepository;
import com.aiagent.core.repository.TempSubmissionQueryRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 분석 결과, 관계, 그룹, 그룹화 완료 보고의 임시 저장. 같은 논리 행을 다시 제출하면 ID를 유지하고 내용을 대체한다.
 *
 * <p>요청 상태 검사와 원자적으로 처리되도록 {@link SubmissionRecorder#submit}의 작업으로 전달해야 한다.
 * 트랜잭션 없이 호출하면 실패한다.
 * 대상과 묶음이 같은 요청에 속하는지는 복합 FK가, 확정 근거와 프로그램의 접근 가능 여부는 이 클래스가 검사한다.
 * 그룹화 세대는 호출자가 정하지 않고 요청의 현재 값을 사용한다.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class TempSubmissionRepository {

    // 요청의 현재 그룹화 세대를 구하는 조회. 다른 SQL 안의 값 자리(%s)에 끼워 넣어, 저장할 때 현재 세대가 자동으로 들어가게 한다.
    private static final String CURRENT_REVISION = "(SELECT grouping_revision FROM analysis_request WHERE id = ?)";

    private final JdbcTemplate jdbc;
    private final ConfirmedDataRepository confirmed;
    private final ProgramRepository programs;
    private final TempSubmissionQueryRepository queries;

    public TempSubmissionRepository(JdbcTemplate jdbc, ConfirmedDataRepository confirmed, ProgramRepository programs,
            TempSubmissionQueryRepository queries) {
        this.jdbc = jdbc;
        this.confirmed = confirmed;
        this.programs = programs;
        this.queries = queries;
    }

    /**
     * 대상의 임시 분석 결과를 저장한다. 이미 있으면 ID를 유지하고 대체한다.
     * 검토 상태는 항상 PENDING_VALIDATION으로 저장한다.
     *
     * @param r 저장할 분석 결과. id와 reviewStatus는 사용하지 않는다
     * @param evidence 판단에 사용한 근거. 기존 연결을 모두 대체한다
     * @return 저장된 임시 결과 ID
     * @throws RequestAccessException 요청과 관련 없는 확정 근거를 참조한 경우
     */
    public long saveResult(TempAnalysisResult r, List<EvidenceRef> evidence) {
        // 처음이면 추가하고, 요청 ID와 대상 ID가 모두 같은 결과가 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // excluded는 방금 넣으려던 새 값을 뜻한다.
        // RETURNING은 저장된 행의 ID를 돌려준다. 추가했으면 새 ID, 수정했으면 기존 ID이다.
        long resultId = jdbc.queryForObject("""
                INSERT INTO temp_analysis_result (request_id, batch_id, target_id, submission_id, purpose, decision_status,
                    confirmed_facts, inference, analysis_scope, analyzed_at, review_status, analyzed_metadata_hash,
                    analyzed_direct_hash, analyzed_coverage_hash, estimated_reclaimable_bytes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_VALIDATION', ?, ?, ?, ?)
                ON CONFLICT (request_id, target_id) DO UPDATE SET
                    batch_id = excluded.batch_id, submission_id = excluded.submission_id, purpose = excluded.purpose,
                    decision_status = excluded.decision_status, confirmed_facts = excluded.confirmed_facts,
                    inference = excluded.inference, analysis_scope = excluded.analysis_scope,
                    analyzed_at = excluded.analyzed_at, review_status = excluded.review_status,
                    analyzed_metadata_hash = excluded.analyzed_metadata_hash,
                    analyzed_direct_hash = excluded.analyzed_direct_hash,
                    analyzed_coverage_hash = excluded.analyzed_coverage_hash,
                    estimated_reclaimable_bytes = excluded.estimated_reclaimable_bytes
                RETURNING id""", Long.class,
                params(r.requestId(), r.batchId(), r.targetId(), r.submissionId(), r.purpose(), r.decisionStatus(),
                        r.confirmedFacts(), r.inference(), r.analysisScope(), r.analyzedAt(), r.analyzedMetadataHash(),
                        r.analyzedDirectHash(), r.analyzedCoverageHash(), r.estimatedReclaimableBytes()));
        replaceEvidence("temp_analysis_evidence", "temp_analysis_result_id", r.requestId(), resultId, evidence);
        return resultId;
    }

    /**
     * 대상 사이의 임시 관계를 저장한다. 현재 세대에 같은 키의 관계가 있으면 ID를 유지하고 대체한다.
     * 내용이 바뀌었거나 이전 세대의 관계를 대체하면, 기존 관계에 의존한 근거·결과·그룹·관계를 같은 트랜잭션에서
     * 재검토 대상으로 표시한다. 이전 세대의 관계는 대체됨으로 바꾼다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 제출이 발생한 묶음 ID
     * @param submissionId 제출 ID
     * @param relationshipKey 역할과 참여 대상을 정규화한 관계 식별 키
     * @param relationshipType 관계 유형. 코드 목록이 정해지지 않아 빈 값만 차단된다
     * @param reasoning 관계를 판단한 이유
     * @param members 참여 대상과 역할. 기존 참여 대상을 모두 대체한다
     * @param evidence 관계의 근거. 기존 연결을 모두 대체한다
     * @return 저장된 임시 관계 ID
     * @throws RequestAccessException 요청과 관련 없는 확정 근거를 참조한 경우
     */
    public long saveRelationship(long requestId, long batchId, String submissionId, String relationshipKey,
            String relationshipType, String reasoning, List<RelationshipMember> members, List<EvidenceRef> evidence) {
        List<Long> replaced = findReplaced(requestId, relationshipKey, relationshipType, reasoning, members, evidence);
        // 같은 식별 키의 관계 중 아직 대체되지 않은 것이 없으면 처음 발견한 관계이다.
        boolean added = jdbc.queryForObject("SELECT count(*) FROM temp_relationship WHERE request_id = ?"
                + " AND relationship_key = ? AND review_status <> 'SUPERSEDED'", Integer.class, requestId, relationshipKey) == 0;
        // 처음이면 추가하고, 현재 세대에 같은 식별 키의 관계가 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // %s 자리에는 현재 그룹화 세대를 구하는 조회(CURRENT_REVISION)가 들어간다. excluded는 방금 넣으려던 새 값을 뜻한다.
        long relationshipId = jdbc.queryForObject("""
                INSERT INTO temp_relationship (request_id, batch_id, submission_id, relationship_key, relationship_type,
                    reasoning, grouping_revision, review_status)
                VALUES (?, ?, ?, ?, ?, ?, %s, 'VALID')
                ON CONFLICT (request_id, relationship_key, grouping_revision) DO UPDATE SET
                    batch_id = excluded.batch_id, submission_id = excluded.submission_id,
                    relationship_type = excluded.relationship_type, reasoning = excluded.reasoning,
                    review_status = excluded.review_status
                RETURNING id""".formatted(CURRENT_REVISION), Long.class,
                requestId, batchId, submissionId, relationshipKey, relationshipType, reasoning, requestId);
        // 기존 참여 대상을 모두 지운다. 바로 아래에서 새 목록으로 다시 넣는다.
        jdbc.update("DELETE FROM temp_relationship_target WHERE request_id = ? AND relationship_id = ?",
                requestId, relationshipId);
        for (RelationshipMember member : members) {
            // 관계에 참여한 대상과 역할을 한 건씩 추가한다.
            jdbc.update("""
                    INSERT INTO temp_relationship_target (request_id, relationship_id, target_id, role)
                    VALUES (?, ?, ?, ?)""", requestId, relationshipId, member.targetId(), member.role());
        }
        replaceEvidence("temp_relationship_evidence", "relationship_id", requestId, relationshipId, evidence);
        for (long id : replaced) {
            if (id != relationshipId) {
                // 이전 세대의 관계를 대체됨(SUPERSEDED)으로 표시한다.
                jdbc.update("UPDATE temp_relationship SET review_status = 'SUPERSEDED' WHERE request_id = ? AND id = ?",
                        requestId, id);
            }
        }
        if (!replaced.isEmpty()) {
            markDependentsForReview(requestId, replaced);
        }
        if (added || !replaced.isEmpty()) {
            markRegroupedMembersForReview(requestId, batchId, members);
        }
        return relationshipId;
    }

    /**
     * 재분석에서 관계를 새로 발견하거나 바꾸면, 참여 대상이 속한 그룹은 그 관계를 모른 채 만든 것이므로 재검토로 표시한다.
     * 그룹화 도중에는 에이전트가 관계를 제출한 뒤 그룹을 제출하므로 표시하지 않는다 (요구사항 8.6).
     */
    private void markRegroupedMembersForReview(long requestId, long batchId, List<RelationshipMember> members) {
        // 재분석 묶음(?2)에서 제출했을 때만, 참여 대상(?3)이 구성원인 유효한 그룹을 재검토로 바꾼다.
        jdbc.update("""
                UPDATE temp_group SET review_status = 'NEEDS_REVIEW'
                WHERE request_id = ?1 AND review_status = 'VALID'
                AND EXISTS (SELECT 1 FROM analysis_batch b WHERE b.id = ?2 AND b.stage = 'REANALYSIS')
                AND id IN (SELECT m.temp_group_id FROM temp_group_target m
                    WHERE m.request_id = ?1 AND m.target_id IN (SELECT value FROM json_each(?3)))""",
                requestId, batchId, json(members.stream().map(RelationshipMember::targetId).toList()));
    }

    /**
     * 새 그룹 때문에 판단이 달라질 수 있는 대상의 임시 결과를 재검토로 표시한다. 다시 분석해 제출하기 전에는 확정되지 않는다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 임시 결과가 있는 대상 ID
     */
    public void markResultForReview(long requestId, long targetId) {
        // 대상의 임시 결과를 재검토로 표시한다.
        jdbc.update("UPDATE temp_analysis_result SET review_status = 'NEEDS_REVIEW' WHERE request_id = ? AND target_id = ?",
                requestId, targetId);
    }

    /**
     * 새 제출이 의미를 바꾸거나 대체하는 기존 관계를 찾는다. 현재 세대의 관계는 내용이 달라진 경우에만 포함한다.
     *
     * @return 임시 관계 ID 목록
     */
    private List<Long> findReplaced(long requestId, String relationshipKey, String relationshipType, String reasoning,
            List<RelationshipMember> members, List<EvidenceRef> evidence) {
        // 같은 식별 키의 관계 중 아직 대체되지 않은 것을 가져온다.
        List<TempRelationship> existing = jdbc.query("""
                SELECT * FROM temp_relationship
                WHERE request_id = ? AND relationship_key = ? AND review_status <> 'SUPERSEDED' ORDER BY id""",
                rowMapper(TempRelationship.class), requestId, relationshipKey);
        // 요청의 현재 그룹화 세대를 가져온다.
        int revision = jdbc.queryForObject("SELECT " + CURRENT_REVISION, Integer.class, requestId);
        return existing.stream()
                .filter(r -> r.groupingRevision() != revision || !r.relationshipType().equals(relationshipType)
                        || !r.reasoning().equals(reasoning)
                        || !Set.copyOf(queries.findRelationshipMembers(requestId, r.id())).equals(Set.copyOf(members))
                        || !Set.copyOf(queries.findRelationshipEvidence(requestId, r.id())).equals(Set.copyOf(evidence)))
                .map(TempRelationship::id).toList();
    }

    /**
     * 바뀐 관계를 출처로 하는 근거와, 그 근거를 직접 또는 간접적으로 사용한 관계·결과·그룹을 재검토 대상으로 표시한다.
     *
     * @param requestId       분석 요청 ID
     * @param relationshipIds 내용이 바뀌었거나 대체된 임시 관계 ID
     */
    private void markDependentsForReview(long requestId, List<Long> relationshipIds) {
        // 바뀐 관계의 영향을 받는 관계를 끝까지 따라가며 모두 찾는다. WITH RECURSIVE는 새로 찾은 결과로 조회를 반복한다.
        // 1) 시작: 바뀐 관계의 ID(?2)를 affected 목록에 넣는다. json_each는 "[1,2]" 같은 글자를 1, 2 목록으로 풀어 준다.
        // 2) 반복: 목록에 있는 관계(a)에서 나온 근거(e)를 찾고, 그 근거를 사용하는 관계(l)를 목록에 추가한다.
        // 3) 끝: 새로 추가할 관계가 없으면 멈춘다. UNION이 이미 있는 ID를 버리므로 관계가 서로 순환해도 멈춘다.
        // 예: A가 바뀜 → A를 근거로 쓰는 B → B를 근거로 쓰는 C이면 결과는 A, B, C이다.
        List<Long> affected = jdbc.queryForList("""
                WITH RECURSIVE affected(id) AS (
                    SELECT value FROM json_each(?2)
                    UNION
                    SELECT l.relationship_id FROM affected a
                    JOIN temp_evidence e ON e.request_id = ?1 AND e.source_temp_relationship_id = a.id
                    JOIN temp_relationship_evidence l ON l.request_id = ?1 AND l.temp_evidence_id = e.id)
                SELECT id FROM affected ORDER BY id""", Long.class, requestId, json(relationshipIds));
        // 영향받은 관계에서 나온 임시 근거를 변경됨(CHANGED)으로 표시한다. 괄호 안은 "[1,2]" 같은 글자를 ID 목록으로 푼 것이다.
        jdbc.update("""
                UPDATE temp_evidence SET validity_status = 'CHANGED'
                WHERE request_id = ? AND source_temp_relationship_id IN (SELECT value FROM json_each(?))""",
                requestId, json(affected));
        List<Long> indirect = new ArrayList<>(affected);
        indirect.removeAll(relationshipIds);
        // 간접적으로 영향받은 관계만 재검토로 표시한다. 바뀐 관계 자신은 이미 처리했으므로 제외한다.
        jdbc.update("""
                UPDATE temp_relationship SET review_status = 'NEEDS_REVIEW'
                WHERE request_id = ? AND review_status = 'VALID' AND id IN (SELECT value FROM json_each(?))""",
                requestId, json(indirect));
        // 영향받은 관계에서 나온 근거를 사용하는 제출의 ID를 찾는 조회. 아래 두 UPDATE의 IN 뒤에 붙는다.
        // 근거 연결(l)과 임시 근거(e)를 연결한 뒤, 근거의 출처가 영향받은 관계인 것만 남긴다.
        // 첫 번째 %s에는 제출 ID 컬럼 이름, 두 번째 %s에는 연결 테이블 이름이 들어간다.
        String usesAffected = """
                (SELECT l.%s FROM %s l JOIN temp_evidence e ON e.request_id = l.request_id AND e.id = l.temp_evidence_id
                 WHERE l.request_id = ?1 AND e.source_temp_relationship_id IN (SELECT value FROM json_each(?2)))""";
        // 영향받은 근거를 사용하는 임시 결과를 재검토로 표시한다.
        jdbc.update("UPDATE temp_analysis_result SET review_status = 'NEEDS_REVIEW' WHERE request_id = ?1 AND id IN "
                + usesAffected.formatted("temp_analysis_result_id", "temp_analysis_evidence"), requestId, json(affected));
        // 영향받은 근거를 사용하는 임시 그룹 중 유효한 것을 재검토로 표시한다.
        jdbc.update("UPDATE temp_group SET review_status = 'NEEDS_REVIEW' WHERE request_id = ?1 AND review_status = 'VALID'"
                + " AND id IN " + usesAffected.formatted("temp_group_id", "temp_group_evidence"), requestId, json(affected));
    }

    private static String json(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
    }

    /**
     * 프로그램의 임시 그룹을 저장한다. 현재 세대에 같은 프로그램의 그룹이 있으면 ID를 유지하고 대체한다.
     * 이미 이 그룹을 포함한 완료 보고가 있으면 무효화한다 (설계 5.6).
     *
     * @param requestId 분석 요청 ID
     * @param batchId 제출이 발생한 묶음 ID
     * @param submissionId 제출 ID
     * @param programId 그룹이 속한 프로그램 ID
     * @param reasoning 그룹으로 묶은 이유
     * @param members 구성원과 역할. 기존 구성원을 모두 대체한다
     * @param evidence 그룹의 근거. 기존 연결을 모두 대체한다
     * @return 저장된 임시 그룹 ID
     * @throws RequestAccessException 사용할 수 없는 프로그램이나 요청과 관련 없는 확정 근거를 참조한 경우
     */
    public long saveGroup(long requestId, long batchId, String submissionId, long programId, String reasoning,
            List<TempGroupMember> members, List<EvidenceRef> evidence) {
        programs.requireVisible(requestId, programId);
        // 처음이면 추가하고, 현재 세대에 같은 프로그램의 그룹이 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // %s 자리에는 현재 그룹화 세대를 구하는 조회(CURRENT_REVISION)가 들어간다. excluded는 방금 넣으려던 새 값을 뜻한다.
        long groupId = jdbc.queryForObject("""
                INSERT INTO temp_group (request_id, batch_id, submission_id, program_id, reasoning, grouping_revision,
                    review_status)
                VALUES (?, ?, ?, ?, ?, %s, 'VALID')
                ON CONFLICT (request_id, program_id, grouping_revision) DO UPDATE SET
                    batch_id = excluded.batch_id, submission_id = excluded.submission_id,
                    reasoning = excluded.reasoning, review_status = excluded.review_status
                RETURNING id""".formatted(CURRENT_REVISION), Long.class,
                requestId, batchId, submissionId, programId, reasoning, requestId);
        // 괄호 안에서 이 그룹(?2)을 포함한 완료 보고의 ID를 찾고, 그 보고를 무효(INVALIDATED)로 바꾼다.
        jdbc.update("""
                UPDATE temp_grouping_report SET validation_status = 'INVALIDATED'
                WHERE request_id = ?1 AND id IN (
                    SELECT report_id FROM temp_grouping_report_group WHERE request_id = ?1 AND group_id = ?2)""",
                requestId, groupId);
        // 기존 구성원의 역할을 모두 지운다. 역할이 구성원을 참조하므로 먼저 지운다.
        jdbc.update("DELETE FROM temp_group_target_role WHERE request_id = ? AND temp_group_id = ?", requestId, groupId);
        // 기존 구성원을 모두 지운다. 바로 아래에서 새 목록으로 다시 넣는다.
        jdbc.update("DELETE FROM temp_group_target WHERE request_id = ? AND temp_group_id = ?", requestId, groupId);
        for (TempGroupMember member : members) {
            // 그룹 구성원을 한 건씩 추가한다.
            jdbc.update("""
                    INSERT INTO temp_group_target (request_id, temp_group_id, target_id, reanalysis_required)
                    VALUES (?, ?, ?, ?)""", params(requestId, groupId, member.targetId(), member.reanalysisRequired()));
            for (ProgramTargetRole role : member.roles()) {
                // 구성원의 역할을 한 건씩 추가한다.
                jdbc.update("""
                        INSERT INTO temp_group_target_role (request_id, temp_group_id, target_id, relationship_type)
                        VALUES (?, ?, ?, ?)""", params(requestId, groupId, member.targetId(), role));
            }
        }
        replaceEvidence("temp_group_evidence", "temp_group_id", requestId, groupId, evidence);
        return groupId;
    }

    /**
     * 그룹화 완료 보고를 저장한다. 현재 세대의 보고가 있으면 ID를 유지하고 대체한다.
     * 검증 상태는 항상 PENDING으로 저장하며, 완료 판정은 application이 수행한다.
     *
     * @param requestId 분석 요청 ID
     * @param batchId 제출이 발생한 묶음 ID
     * @param submissionId 제출 ID
     * @param submittedAt 제출 시각
     * @param targets 검토한 대상과 미소속 여부. 기존 목록을 모두 대체한다
     * @param groupIds 보고에 포함할 임시 그룹 ID 목록. 기존 목록을 모두 대체한다
     * @return 저장된 완료 보고 ID
     */
    public long saveReport(long requestId, long batchId, String submissionId, Instant submittedAt,
            List<GroupingReportTarget> targets, List<Long> groupIds) {
        // 처음이면 추가하고, 현재 세대의 완료 보고가 이미 있으면(ON CONFLICT) 그 행을 수정한다.
        // %s 자리에는 현재 그룹화 세대를 구하는 조회(CURRENT_REVISION)가 들어간다. excluded는 방금 넣으려던 새 값을 뜻한다.
        long reportId = jdbc.queryForObject("""
                INSERT INTO temp_grouping_report (request_id, batch_id, submission_id, submitted_at, grouping_revision,
                    validation_status)
                VALUES (?, ?, ?, ?, %s, 'PENDING')
                ON CONFLICT (request_id, grouping_revision) DO UPDATE SET
                    batch_id = excluded.batch_id, submission_id = excluded.submission_id,
                    submitted_at = excluded.submitted_at, validation_status = excluded.validation_status
                RETURNING id""".formatted(CURRENT_REVISION), Long.class,
                params(requestId, batchId, submissionId, submittedAt, requestId));
        // 기존 검토 대상 목록을 모두 지운다. 바로 아래에서 다시 넣는다.
        jdbc.update("DELETE FROM temp_grouping_report_target WHERE request_id = ? AND report_id = ?", requestId, reportId);
        // 기존 그룹 목록을 모두 지운다. 바로 아래에서 다시 넣는다.
        jdbc.update("DELETE FROM temp_grouping_report_group WHERE request_id = ? AND report_id = ?", requestId, reportId);
        for (GroupingReportTarget target : targets) {
            // 검토한 대상과 미소속 여부를 한 건씩 추가한다.
            jdbc.update("""
                    INSERT INTO temp_grouping_report_target (request_id, report_id, target_id, is_ungrouped)
                    VALUES (?, ?, ?, ?)""", params(requestId, reportId, target.targetId(), target.ungrouped()));
        }
        for (long groupId : groupIds) {
            // 보고에 포함된 그룹을 한 건씩 추가한다.
            jdbc.update("INSERT INTO temp_grouping_report_group (request_id, report_id, group_id) VALUES (?, ?, ?)",
                    requestId, reportId, groupId);
        }
        return reportId;
    }

    /**
     * 임시 제출의 근거 연결을 모두 지우고 새로 저장한다.
     *
     * @param table 근거 연결 테이블 이름. 이 클래스의 상수 문자열만 전달한다
     * @param parentColumn 제출 ID가 들어가는 컬럼 이름. 이 클래스의 상수 문자열만 전달한다
     * @param requestId 분석 요청 ID
     * @param parentId 근거를 연결할 임시 결과, 관계 또는 그룹의 ID
     * @param evidence 연결할 근거 목록
     * @throws RequestAccessException 요청과 관련 없는 확정 근거를 참조한 경우
     */
    private void replaceEvidence(String table, String parentColumn, long requestId, long parentId,
            List<EvidenceRef> evidence) {
        // 이 제출의 기존 근거 연결을 모두 지운다.
        jdbc.update("DELETE FROM " + table + " WHERE request_id = ? AND " + parentColumn + " = ?", requestId, parentId);
        for (EvidenceRef ref : evidence) {
            if (ref.evidenceId() != null) {
                confirmed.requireEvidenceVisible(requestId, ref.evidenceId());
            }
            // 근거 연결을 한 건씩 추가한다. 확정 근거 ID와 임시 근거 ID 중 하나만 값이 있고 나머지는 NULL이다.
            jdbc.update("INSERT INTO " + table + " (request_id, " + parentColumn + ", evidence_id, temp_evidence_id)"
                    + " VALUES (?, ?, ?, ?)", requestId, parentId, ref.evidenceId(), ref.tempEvidenceId());
        }
    }
}
