package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.aiagent.core.model.AnalysisResult;
import com.aiagent.core.model.Evidence;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.Program;
import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProgramTarget;
import com.aiagent.core.model.Relationship;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.RequestTarget;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetMetadata;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TempAnalysisResult;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.model.TempGroup;
import com.aiagent.core.model.TempGroupingReport;
import com.aiagent.core.model.TempRelationship;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.core.repository.TempSubmissionQueryRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 확정 계획에 필요한 조회. 요청 범위로 제한된 core의 조회와 달리, 삭제나 근거 변경의 영향을 받는
 * 요청 밖의 확정 데이터도 찾는다.
 */
@Repository
public class FinalizationQueryRepository {

    /** ID 목록을 JSON 배열 하나로 바인딩한다. */
    private static final String IDS = "(SELECT value FROM json_each(?))";

    private final JdbcTemplate jdbc;
    private final RequestRepository requests;
    private final TempSubmissionQueryRepository submissions;

    public FinalizationQueryRepository(JdbcTemplate jdbc, RequestRepository requests,
            TempSubmissionQueryRepository submissions) {
        this.jdbc = jdbc;
        this.requests = requests;
        this.submissions = submissions;
    }

    /**
     * 요청의 임시 데이터와 관련 확정 데이터를 읽는다. 같은 시점의 값을 읽도록 트랜잭션 안에서 호출해야 한다.
     *
     * @param requestId 분석 요청 ID
     * @return 요청 데이터
     * @throws RequestAccessException 없거나 이미 정리된 요청인 경우
     */
    public RequestSnapshot load(long requestId) {
        var request = requests.findById(requestId)
                .orElseThrow(() -> new RequestAccessException("없거나 이미 정리된 요청입니다: " + requestId));
        Map<Long, TempRelationship> relationships = byKey(rows(TempRelationship.class, "temp_relationship", requestId),
                TempRelationship::id);
        Map<Long, TempGroup> groups = byKey(rows(TempGroup.class, "temp_group", requestId), TempGroup::id);
        TempGroupingReport report = submissions.findReport(requestId, request.groupingRevision()).orElse(null);
        return new RequestSnapshot(request,
                // 다음 중 하나라도 맞는 대상을 가져온다. ?1은 모두 같은 요청 ID이다.
                // - 이 요청이 등록한 임시 대상
                // - 괄호 안에서 찾은, 요청의 허용 목록에 있는 대상
                byKey(jdbc.query("""
                        SELECT * FROM target WHERE created_request_id = ?1
                        OR id IN (SELECT target_id FROM request_target WHERE request_id = ?1) ORDER BY id""",
                        rowMapper(Target.class), requestId), Target::id),
                byKey(rows(RequestTarget.class, "request_target", requestId), RequestTarget::targetId),
                byKey(rows(TargetObservation.class, "temp_target_metadata", requestId), TargetObservation::targetId),
                // 묶음별 대상 목록(bt)에는 묶음의 단계가 없으므로 묶음(b)을 연결해 단계를 확인한다.
                // 그룹화(GROUPING)가 아닌(<>) 묶음의 대상만 남기고, 여러 묶음에 나온 대상도 한 번만 가져온다(DISTINCT).
                new LinkedHashSet<>(jdbc.queryForList(
                        """
                        SELECT DISTINCT bt.target_id FROM analysis_batch_target bt
                        JOIN analysis_batch b ON b.request_id = bt.request_id AND b.id = bt.batch_id
                        WHERE bt.request_id = ? AND b.stage <> 'GROUPING'""", Long.class, requestId)),
                // 다음 중 하나라도 맞는 프로그램을 가져온다. 괄호 안의 조회는 각각 프로그램 ID 목록을 만든다.
                // - 이 요청이 등록한 프로그램
                // - 이 요청에서 제출된 임시 그룹의 프로그램
                // - 이 요청에서 설치 정보를 관찰한 프로그램
                // - 요청에 허용된 대상이 이미 확정 그룹으로 속해 있는 프로그램
                byKey(jdbc.query("""
                        SELECT * FROM program WHERE created_request_id = ?1
                        OR id IN (SELECT program_id FROM temp_group WHERE request_id = ?1)
                        OR id IN (SELECT program_id FROM temp_program_observation WHERE request_id = ?1)
                        OR id IN (SELECT g.program_id FROM program_target g
                                  JOIN request_target rt ON rt.target_id = g.target_id WHERE rt.request_id = ?1)
                        ORDER BY id""", rowMapper(Program.class), requestId), Program::id),
                rows(ProgramObservation.class, "temp_program_observation", requestId),
                byKey(rows(TempAnalysisResult.class, "temp_analysis_result", requestId), TempAnalysisResult::targetId),
                evidenceRefs("temp_analysis_evidence", "temp_analysis_result_id", requestId),
                byKey(rows(TempEvidence.class, "temp_evidence", requestId), TempEvidence::id),
                relationships,
                mapKeys(relationships, id -> submissions.findRelationshipMembers(requestId, id)),
                evidenceRefs("temp_relationship_evidence", "relationship_id", requestId),
                groups,
                mapKeys(groups, id -> submissions.findGroupMembers(requestId, id)),
                evidenceRefs("temp_group_evidence", "temp_group_id", requestId),
                report,
                report == null ? List.of() : submissions.findReportTargets(requestId, report.id()),
                report == null ? List.of() : submissions.findReportGroupIds(requestId, report.id()),
                byKey(forRequestTargets(TargetMetadata.class, "target_metadata", requestId), TargetMetadata::targetId),
                byKey(forRequestTargets(AnalysisResult.class, "analysis_result", requestId), AnalysisResult::targetId),
                forRequestTargets(ProgramTarget.class, "program_target", requestId));
    }

    /**
     * 확정 대상과 저장된 모든 하위 확정 대상을 찾는다.
     *
     * @param targetId 최상위 대상 ID
     * @return 자신을 포함한 대상 ID 목록
     */
    public List<Long> findConfirmedTree(long targetId) {
        // 대상 자신과 그 아래의 모든 확정 대상을 찾는다.
        // 1) WITH root: 기준 대상의 ID와 "경로\"(prefix)를 구해 root라는 이름의 임시 결과로 둔다.
        //    CASE는 if문과 같다. 경로가 이미 \로 끝나면 그대로 쓰고, 아니면 끝에 \를 붙인다(||는 문자열 연결).
        // 2) SELECT: 자기 자신이거나, 경로의 앞부분(substr)이 prefix와 같은 대상을 찾는다.
        // 예: 기준이 "C:\old"이면 "C:\old\a.txt"는 찾고, 이름만 비슷한 "C:\old2"는 "C:\old\"로 시작하지 않아 빠진다.
        return jdbc.queryForList("""
                WITH root AS MATERIALIZED (
                    SELECT id, CASE WHEN absolute_path LIKE '%\\' THEN absolute_path ELSE absolute_path || '\\' END AS prefix
                    FROM target WHERE id = ? AND registration_status = 'CONFIRMED')
                SELECT t.id FROM target t, root WHERE t.registration_status = 'CONFIRMED'
                AND (t.id = root.id OR substr(t.absolute_path, 1, length(root.prefix)) = root.prefix)
                ORDER BY t.id""", Long.class, targetId);
    }

    /**
     * 요청이 등록한 임시 대상과 경로가 같은 확정 대상을 찾는다.
     *
     * @param requestId 분석 요청 ID
     * @return 임시 대상 ID별 같은 경로의 확정 대상 ID
     */
    public Map<Long, Long> findConfirmedWithSamePath(long requestId) {
        record Pair(long provisionalId, long confirmedId) {
        }
        // 같은 target 테이블을 두 번 사용한다. p는 이 요청의 임시 대상, c는 확정 대상이다.
        // 경로가 같은 것끼리 연결해 "임시 대상 ID - 확정 대상 ID" 쌍을 가져온다. 경로가 같은 확정 대상이 없으면 빠진다.
        return jdbc.query("""
                SELECT p.id AS provisional_id, c.id AS confirmed_id FROM target p
                JOIN target c ON c.absolute_path = p.absolute_path AND c.registration_status = 'CONFIRMED'
                WHERE p.created_request_id = ? AND p.registration_status = 'PROVISIONAL'""", rowMapper(Pair.class), requestId)
                .stream().collect(Collectors.toMap(Pair::provisionalId, Pair::confirmedId));
    }

    /**
     * 부모가 비어 있는 확정 대상을 찾는다.
     *
     * @return 대상 목록(ID 순)
     */
    public List<Target> findConfirmedWithoutParent() {
        // 부모가 비어 있는 확정 대상을 모두 가져온다.
        return jdbc.query("SELECT * FROM target WHERE parent_id IS NULL AND registration_status = 'CONFIRMED' ORDER BY id",
                rowMapper(Target.class));
    }

    /**
     * 요청에 허용되지 않았지만 확정 판단이 있는 대상을 찾는다. 상위 폴더의 예상 확보 용량을 단정할 수 없는지 확인할 때 사용한다.
     *
     * @param requestId 분석 요청 ID
     * @return 대상 목록
     */
    public List<Target> findJudgedTargetsOutside(long requestId) {
        // JOIN: 확정 판단이 있는 대상만 남긴다.
        // NOT IN: 그중 요청의 허용 목록에 있는 대상을 뺀다.
        return jdbc.query("""
                SELECT t.* FROM target t JOIN analysis_result r ON r.target_id = t.id
                WHERE t.id NOT IN (SELECT target_id FROM request_target WHERE request_id = ?) ORDER BY t.id""",
                rowMapper(Target.class), requestId);
    }

    /**
     * 주어진 대상, 프로그램, 관계 중 하나라도 출처로 사용하는 확정 근거를 찾는다.
     *
     * @param targetIds       출처 대상 ID
     * @param programIds      출처 프로그램 ID
     * @param relationshipIds 출처 관계 ID
     * @return 확정 근거 ID 목록
     */
    public List<Long> findEvidenceIdsBySource(Collection<Long> targetIds, Collection<Long> programIds,
            Collection<Long> relationshipIds) {
        // 출처가 주어진 대상, 프로그램, 관계 중 하나라도 해당하는 근거의 ID를 가져온다.
        // IDS는 "[1,2,3]" 같은 글자를 json_each로 풀어 1, 2, 3 목록으로 만드는 조회이다. 몇 개든 ? 하나로 전달할 수 있다.
        return jdbc.queryForList("SELECT id FROM evidence WHERE source_target_id IN " + IDS
                + " OR source_program_id IN " + IDS + " OR source_relationship_id IN " + IDS + " ORDER BY id",
                Long.class, json(targetIds), json(programIds), json(relationshipIds));
    }

    /**
     * 주어진 근거를 사용하는 확정 관계를 찾는다.
     *
     * @param evidenceIds 확정 근거 ID
     * @return 확정 관계 ID 목록
     */
    public List<Long> findRelationshipIdsByEvidence(Collection<Long> evidenceIds) {
        // 주어진 근거에 연결된 관계의 ID를 중복 없이 가져온다.
        return jdbc.queryForList("SELECT DISTINCT relationship_id FROM relationship_evidence WHERE evidence_id IN " + IDS
                + " ORDER BY relationship_id", Long.class, json(evidenceIds));
    }

    /**
     * 주어진 대상이 참여한 확정 관계를 찾는다.
     *
     * @param targetIds 대상 ID
     * @return 확정 관계 ID 목록
     */
    public List<Long> findRelationshipIdsByMember(Collection<Long> targetIds) {
        // 주어진 대상이 참여한 관계의 ID를 중복 없이 가져온다.
        return jdbc.queryForList("SELECT DISTINCT relationship_id FROM relationship_target WHERE target_id IN " + IDS
                + " ORDER BY relationship_id", Long.class, json(targetIds));
    }

    /**
     * 주어진 근거를 사용하는 확정 판단의 대상을 찾는다.
     *
     * @param evidenceIds 확정 근거 ID
     * @return 대상 ID 목록
     */
    public List<Long> findResultTargetIdsByEvidence(Collection<Long> evidenceIds) {
        // 판단(r)과 근거 연결(l)을 연결해, 주어진 근거를 사용하는 판단의 대상 ID를 찾는다.
        // 한 판단이 주어진 근거를 여러 개 사용해도 한 번만 나온다(DISTINCT).
        return jdbc.queryForList("""
                SELECT DISTINCT r.target_id FROM analysis_result r JOIN analysis_evidence l ON l.analysis_result_id = r.id
                WHERE l.evidence_id IN """ + IDS + " ORDER BY r.target_id", Long.class, json(evidenceIds));
    }

    /**
     * 주어진 근거를 사용하는 확정 그룹 구성원을 찾는다.
     *
     * @param evidenceIds 확정 근거 ID
     * @return 구성원 목록
     */
    public List<ProgramMember> findMembersByEvidence(Collection<Long> evidenceIds) {
        // 주어진 근거에 연결된 그룹 구성원을 중복 없이 가져온다.
        return jdbc.query("SELECT DISTINCT program_id, target_id FROM program_target_evidence WHERE evidence_id IN " + IDS
                + " ORDER BY program_id, target_id", rowMapper(ProgramMember.class), json(evidenceIds));
    }

    /**
     * 주어진 대상의 모든 확정 그룹 연결을 찾는다.
     *
     * @param targetIds 대상 ID
     * @return 구성원 목록
     */
    public List<ProgramMember> findMembersByTarget(Collection<Long> targetIds) {
        // 주어진 대상이 속한 모든 그룹 연결을 가져온다.
        return jdbc.query("SELECT program_id, target_id FROM program_target WHERE target_id IN " + IDS
                + " ORDER BY program_id, target_id", rowMapper(ProgramMember.class), json(targetIds));
    }

    /**
     * 주어진 프로그램의 확정 그룹 구성원 중 확정 판단이 있는 대상을 찾는다. 이번 요청의 범위 밖에 있는 대상도 포함한다.
     *
     * @param programIds 프로그램 ID
     * @return 대상 ID 목록
     */
    public List<Long> findJudgedMembers(Collection<Long> programIds) {
        // 그룹 구성원(p)에 판단(r)을 연결해 판단이 있는 대상만 남긴다. 여러 그룹에 속해도 한 번만 나온다(DISTINCT).
        return jdbc.queryForList("""
                SELECT DISTINCT p.target_id FROM program_target p JOIN analysis_result r ON r.target_id = p.target_id
                WHERE p.program_id IN """ + IDS + " ORDER BY p.target_id", Long.class, json(programIds));
    }

    /**
     * 주어진 프로그램의 확정 그룹에서 재검토가 필요한 구성원을 찾는다. 이번 요청의 범위 밖에 있는 구성원도 포함한다.
     *
     * @param programIds 프로그램 ID
     * @return 구성원 목록
     */
    public List<ProgramMember> findMembersNeedingReview(Collection<Long> programIds) {
        // 이전 요청에서 재검토 필요로 표시한 그룹 연결을 가져온다.
        return jdbc.query("SELECT program_id, target_id FROM program_target WHERE validity_status = 'NEEDS_REVIEW'"
                + " AND program_id IN " + IDS + " ORDER BY program_id, target_id", rowMapper(ProgramMember.class),
                json(programIds));
    }

    /**
     * 확정 근거 한 건을 조회한다.
     *
     * @param evidenceId 확정 근거 ID
     * @return 근거. 없으면 빈 값
     */
    public Optional<Evidence> findEvidence(long evidenceId) {
        // 근거 한 건을 가져온다.
        return jdbc.query("SELECT * FROM evidence WHERE id = ?", rowMapper(Evidence.class), evidenceId)
                .stream().findFirst();
    }

    /**
     * 확정 판단에 연결된 근거를 조회한다.
     *
     * @param resultId 확정 판단 ID
     * @return 확정 근거 ID 목록
     */
    public List<Long> findResultEvidenceIds(long resultId) {
        // 판단에 연결된 근거 ID를 가져온다.
        return jdbc.queryForList("SELECT evidence_id FROM analysis_evidence WHERE analysis_result_id = ? ORDER BY evidence_id",
                Long.class, resultId);
    }

    /**
     * 확정 관계 한 건을 조회한다.
     *
     * @param relationshipId 확정 관계 ID
     * @return 관계. 없으면 빈 값
     */
    public Optional<Relationship> findRelationship(long relationshipId) {
        // 관계 한 건을 가져온다.
        return jdbc.query("SELECT * FROM relationship WHERE id = ?", rowMapper(Relationship.class), relationshipId)
                .stream().findFirst();
    }

    /**
     * 식별 키가 같은 확정 관계를 조회한다.
     *
     * @param relationshipKey 역할과 참여 대상을 정규화한 관계 식별 키
     * @return 관계. 없으면 빈 값
     */
    public Optional<Relationship> findRelationshipByKey(String relationshipKey) {
        // 식별 키로 관계를 가져온다. 키는 중복될 수 없어 최대 한 건이다.
        return jdbc.query("SELECT * FROM relationship WHERE relationship_key = ?", rowMapper(Relationship.class),
                relationshipKey).stream().findFirst();
    }

    /**
     * 확정 관계에 참여한 대상과 역할을 조회한다.
     *
     * @param relationshipId 확정 관계 ID
     * @return 참여 대상 목록
     */
    public List<RelationshipMember> findRelationshipMembers(long relationshipId) {
        // 관계에 참여한 대상과 역할을 가져온다.
        return jdbc.query("SELECT target_id, role FROM relationship_target WHERE relationship_id = ? ORDER BY target_id, role",
                rowMapper(RelationshipMember.class), relationshipId);
    }

    /**
     * 확정 관계에 연결된 근거를 조회한다.
     *
     * @param relationshipId 확정 관계 ID
     * @return 확정 근거 ID 목록
     */
    public List<Long> findRelationshipEvidenceIds(long relationshipId) {
        // 관계에 연결된 근거 ID를 가져온다.
        return jdbc.queryForList("SELECT evidence_id FROM relationship_evidence WHERE relationship_id = ? ORDER BY evidence_id",
                Long.class, relationshipId);
    }

    /**
     * 프로그램의 확정 설치 정보를 조회한다.
     *
     * @param programId 프로그램 ID
     * @return 설치 정보. 없으면 빈 값
     */
    public Optional<ProgramMetadata> findProgramMetadata(long programId) {
        // 프로그램의 확정 설치 정보를 가져온다.
        return jdbc.query("SELECT * FROM program_metadata WHERE program_id = ?", rowMapper(ProgramMetadata.class), programId)
                .stream().findFirst();
    }

    /**
     * 요청 ID를 가진 임시 테이블의 모든 행을 읽는다.
     *
     * @param type      행을 담을 record 클래스
     * @param table     테이블 이름. 이 클래스의 상수 문자열만 전달한다
     * @param requestId 분석 요청 ID
     * @return 행 목록
     */
    private <T> List<T> rows(Class<T> type, String table, long requestId) {
        // 테이블에서 이 요청의 행을 모두 가져온다. rowid는 SQLite가 행마다 붙이는 내부 번호이다.
        return jdbc.query("SELECT * FROM " + table + " WHERE request_id = ? ORDER BY rowid", rowMapper(type), requestId);
    }

    /**
     * 요청에 허용된 대상의 확정 데이터를 읽는다.
     *
     * @param type      행을 담을 record 클래스
     * @param table     target_id 컬럼을 가진 확정 테이블 이름. 이 클래스의 상수 문자열만 전달한다
     * @param requestId 분석 요청 ID
     * @return 행 목록
     */
    private <T> List<T> forRequestTargets(Class<T> type, String table, long requestId) {
        // 확정 테이블에서 요청의 허용 목록에 있는 대상의 행만 가져온다.
        return jdbc.query("SELECT c.* FROM " + table + " c JOIN request_target rt ON rt.target_id = c.target_id"
                + " WHERE rt.request_id = ? ORDER BY c.rowid", rowMapper(type), requestId);
    }

    /**
     * 임시 제출의 근거 연결을 제출 ID별로 묶어 읽는다.
     *
     * @param table        근거 연결 테이블 이름. 이 클래스의 상수 문자열만 전달한다
     * @param parentColumn 제출 ID가 들어 있는 컬럼 이름. 이 클래스의 상수 문자열만 전달한다
     * @param requestId    분석 요청 ID
     * @return 제출 ID별 근거 참조 목록
     */
    private Map<Long, List<EvidenceRef>> evidenceRefs(String table, String parentColumn, long requestId) {
        record Link(long parentId, Long evidenceId, Long tempEvidenceId) {
        }
        // 요청의 근거 연결을 모두 가져온다. 테이블마다 이름이 다른 제출 ID 컬럼은 parent_id로 통일한다.
        return jdbc.query("SELECT " + parentColumn + " AS parent_id, evidence_id, temp_evidence_id FROM " + table
                + " WHERE request_id = ? ORDER BY id", rowMapper(Link.class), requestId).stream()
                .collect(Collectors.groupingBy(Link::parentId, LinkedHashMap::new, Collectors.mapping(
                        link -> new EvidenceRef(link.evidenceId(), link.tempEvidenceId()), Collectors.toList())));
    }

    private static <T> Map<Long, T> byKey(List<T> rows, Function<T, Long> key) {
        return rows.stream().collect(Collectors.toMap(key, Function.identity(), (a, b) -> b, LinkedHashMap::new));
    }

    private static <T, R> Map<Long, R> mapKeys(Map<Long, T> source, Function<Long, R> value) {
        return source.keySet().stream().collect(Collectors.toMap(Function.identity(), value, (a, b) -> b, LinkedHashMap::new));
    }

    private static String json(Collection<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
    }
}
