package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.AnalysisResult;
import com.aiagent.core.model.Evidence;
import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.ProgramTarget;
import com.aiagent.core.model.Relationship;
import com.aiagent.core.model.TargetMetadata;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 확정 데이터의 읽기 전용 조회. 요청에 허용된 대상과 관련된 데이터만 반환한다. */
@Repository
public class ConfirmedDataRepository {

    /** 요청(?1)에 허용된 대상이 참여한 관계 */
    private static final String VISIBLE_RELATIONSHIPS = """
            SELECT l.relationship_id FROM relationship_target l
            JOIN request_target rt ON rt.target_id = l.target_id WHERE rt.request_id = ?1""";

    /** 요청(?1)에 허용된 대상이 출처이거나, 그 대상의 판단·그룹·관계가 사용한 근거 */
    private static final String VISIBLE_EVIDENCE = """
            SELECT e.id FROM evidence e JOIN request_target rt ON rt.target_id = e.source_target_id
            WHERE rt.request_id = ?1
            UNION SELECT l.evidence_id FROM analysis_evidence l
            JOIN analysis_result r ON r.id = l.analysis_result_id
            JOIN request_target rt ON rt.target_id = r.target_id WHERE rt.request_id = ?1
            UNION SELECT l.evidence_id FROM program_target_evidence l
            JOIN request_target rt ON rt.target_id = l.target_id WHERE rt.request_id = ?1
            UNION SELECT l.evidence_id FROM relationship_evidence l
            WHERE l.relationship_id IN (%s)""".formatted(VISIBLE_RELATIONSHIPS);

    private final JdbcTemplate jdbc;

    public ConfirmedDataRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 대상의 확정 메타데이터를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 확정 메타데이터. 없거나 요청에 허용되지 않은 대상이면 빈 값
     */
    public Optional<TargetMetadata> findTargetMetadata(long requestId, long targetId) {
        // 메타데이터(m)와 요청의 허용 목록(rt)을 대상 ID가 같은 것끼리 연결한다(JOIN).
        // 허용 목록에 없는 대상은 연결될 짝이 없어 결과에서 빠진다. 그래서 허용된 대상만 조회된다.
        return jdbc.query("""
                SELECT m.* FROM target_metadata m JOIN request_target rt ON rt.target_id = m.target_id
                WHERE rt.request_id = ? AND m.target_id = ?""", rowMapper(TargetMetadata.class), requestId, targetId)
                .stream().findFirst();
    }

    /**
     * 프로그램의 확정 설치 정보를 조회한다.
     * 설치 정보는 특정 대상에 속하지 않으므로 확정 프로그램이면 모든 요청에서 조회할 수 있다.
     *
     * @param programId 프로그램 ID
     * @return 확정 설치 정보. 없으면 빈 값
     */
    public Optional<ProgramMetadata> findProgramMetadata(long programId) {
        // 프로그램 ID로 설치 정보를 가져온다. 요청 제한은 없다.
        return jdbc.query("SELECT * FROM program_metadata WHERE program_id = ?",
                rowMapper(ProgramMetadata.class), programId).stream().findFirst();
    }

    /**
     * 대상의 최신 확정 판단을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 확정 판단. 없거나 요청에 허용되지 않은 대상이면 빈 값
     */
    public Optional<AnalysisResult> findResult(long requestId, long targetId) {
        // 판단(r)과 요청의 허용 목록(rt)을 대상 ID가 같은 것끼리 연결한다(JOIN).
        // 허용 목록에 없는 대상은 연결될 짝이 없어 결과에서 빠진다.
        return jdbc.query("""
                SELECT r.* FROM analysis_result r JOIN request_target rt ON rt.target_id = r.target_id
                WHERE rt.request_id = ? AND r.target_id = ?""", rowMapper(AnalysisResult.class), requestId, targetId)
                .stream().findFirst();
    }

    /**
     * 대상의 확정 판단에 연결된 근거를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 근거 목록. 없거나 허용되지 않은 대상이면 빈 목록
     */
    public List<Evidence> findResultEvidence(long requestId, long targetId) {
        // 근거(e)에는 어떤 판단에 쓰였는지가 없으므로 테이블을 차례로 연결해 찾는다.
        // 1) 근거(e) - 연결 테이블(l): 이 근거를 사용하는 판단의 ID를 얻는다.
        // 2) 연결 테이블(l) - 판단(r): 그 판단이 어떤 대상에 대한 것인지 얻는다.
        // 3) 판단(r) - 허용 목록(rt): 요청에 허용된 대상인지 확인한다.
        return jdbc.query("""
                SELECT e.* FROM evidence e
                JOIN analysis_evidence l ON l.evidence_id = e.id
                JOIN analysis_result r ON r.id = l.analysis_result_id
                JOIN request_target rt ON rt.target_id = r.target_id
                WHERE rt.request_id = ? AND r.target_id = ? ORDER BY e.id""",
                rowMapper(Evidence.class), requestId, targetId);
    }

    /**
     * 프로그램 그룹의 구성원 중 요청에 허용된 대상만 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param programId 프로그램 ID
     * @return 구성원 목록
     */
    public List<ProgramTarget> findGroupMembers(long requestId, long programId) {
        // 프로그램 그룹의 구성원 중 허용 목록에 있는 대상만 가져온다.
        return jdbc.query("""
                SELECT g.* FROM program_target g JOIN request_target rt ON rt.target_id = g.target_id
                WHERE rt.request_id = ? AND g.program_id = ? ORDER BY g.target_id""",
                rowMapper(ProgramTarget.class), requestId, programId);
    }

    /**
     * 요청에 허용된 대상이 참여한 확정 관계를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 관계 목록(ID 순)
     */
    public List<Relationship> findRelationships(long requestId, int limit, int offset) {
        // 괄호 안의 VISIBLE_RELATIONSHIPS가 먼저 요청에서 볼 수 있는 관계 ID 목록을 만들고, 그 목록에 있는(IN) 관계만 가져온다.
        // LIMIT은 가져올 개수, OFFSET은 앞에서 건너뛸 개수이다.
        // ?1, ?2, ?3은 몇 번째로 전달한 값인지를 뜻한다. ?1(요청 ID)은 괄호 안에서 쓰인다.
        return jdbc.query("SELECT * FROM relationship WHERE id IN (" + VISIBLE_RELATIONSHIPS
                + ") ORDER BY id LIMIT ?2 OFFSET ?3", rowMapper(Relationship.class), requestId, limit, offset);
    }

    /**
     * 확정 관계가 요청과 관련 있는지 검사한다.
     *
     * @param requestId 분석 요청 ID
     * @param relationshipId 확정 관계 ID
     * @throws RequestAccessException 요청에 허용된 대상이 참여하지 않은 관계인 경우
     */
    public void requireRelationshipVisible(long requestId, long relationshipId) {
        if (!exists(VISIBLE_RELATIONSHIPS, requestId, relationshipId)) {
            throw new RequestAccessException("요청과 관련 없는 확정 관계입니다: " + relationshipId);
        }
    }

    /**
     * 확정 근거가 요청과 관련 있는지 검사한다.
     *
     * @param requestId 분석 요청 ID
     * @param evidenceId 확정 근거 ID
     * @throws RequestAccessException 요청에 허용된 대상과 관련 없는 근거인 경우
     */
    public void requireEvidenceVisible(long requestId, long evidenceId) {
        if (!exists(VISIBLE_EVIDENCE, requestId, evidenceId)) {
            throw new RequestAccessException("요청과 관련 없는 확정 근거입니다: " + evidenceId);
        }
    }

    /**
     * ID가 요청에서 볼 수 있는 ID 목록에 포함되는지 확인한다.
     *
     * @param visibleIds 볼 수 있는 ID를 구하는 SQL. 이 클래스의 상수만 전달한다
     * @param requestId 분석 요청 ID
     * @param id 확인할 ID
     * @return 포함되면 true
     */
    private boolean exists(String visibleIds, long requestId, long id) {
        // "찾는 ID(?2)가 볼 수 있는 ID 목록 안에 있는가?"를 묻는다. 있으면 1(true), 없으면 0(false)이 나온다.
        // 테이블의 행이 아니라 질문의 답만 필요하므로 FROM이 없다.
        return jdbc.queryForObject("SELECT ?2 IN (" + visibleIds + ")", Boolean.class, requestId, id);
    }
}
