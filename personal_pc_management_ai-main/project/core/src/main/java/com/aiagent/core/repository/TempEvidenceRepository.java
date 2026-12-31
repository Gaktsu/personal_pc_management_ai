package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.TempEvidence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 현재 요청에서 수집한 근거. */
@Repository
public class TempEvidenceRepository {

    private final JdbcTemplate jdbc;
    private final ProgramRepository programs;
    private final ConfirmedDataRepository confirmed;

    public TempEvidenceRepository(JdbcTemplate jdbc, ProgramRepository programs, ConfirmedDataRepository confirmed) {
        this.jdbc = jdbc;
        this.programs = programs;
        this.confirmed = confirmed;
    }

    /**
     * 현재 요청에서 수집한 근거를 저장한다.
     * 대상과 임시 관계 출처가 같은 요청에 속하는지는 복합 FK가 검사한다.
     * 요청 ID가 없는 프로그램과 확정 관계 출처는 여기서 검사한다.
     *
     * <p>대상이 출처이면 근거를 만들 때 사용한 관찰값의 지문 세 개를 함께 전달해야 한다. 지문이 없거나 확정 시점의 관찰값과
     * 다르면 이 근거를 사용한 판단은 확정되지 않는다.
     *
     * @param e 저장할 근거. id와 validityStatus는 사용하지 않으며 VALID로 시작한다
     * @return 새로 발급된 임시 근거 ID
     * @throws RequestAccessException 출처로 사용할 수 없는 프로그램이나 확정 관계인 경우
     */
    public long insert(TempEvidence e) {
        if (e.sourceProgramId() != null) {
            programs.requireVisible(e.requestId(), e.sourceProgramId());
        }
        if (e.sourceRelationshipId() != null) {
            confirmed.requireRelationshipVisible(e.requestId(), e.sourceRelationshipId());
        }
        // 임시 근거를 추가하고, 자동 발급된 ID를 바로 돌려받는다(RETURNING).
        return jdbc.queryForObject("""
                INSERT INTO temp_evidence (request_id, type, source, content, source_program_id, content_hash,
                    collected_at, source_target_id, source_relationship_id, source_temp_relationship_id,
                    source_metadata_hash, source_direct_hash, source_coverage_hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                params(e.requestId(), e.type(), e.source(), e.content(), e.sourceProgramId(), e.contentHash(),
                        e.collectedAt(), e.sourceTargetId(), e.sourceRelationshipId(), e.sourceTempRelationshipId(),
                        e.sourceMetadataHash(), e.sourceDirectHash(), e.sourceCoverageHash()));
    }

    /**
     * 임시 근거 한 건을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param tempEvidenceId 임시 근거 ID
     * @return 임시 근거. 없거나 다른 요청의 근거이면 빈 값
     */
    public Optional<TempEvidence> find(long requestId, long tempEvidenceId) {
        // 해당 요청의 임시 근거 한 건을 가져온다.
        return jdbc.query("SELECT * FROM temp_evidence WHERE request_id = ? AND id = ?",
                rowMapper(TempEvidence.class), requestId, tempEvidenceId).stream().findFirst();
    }

    /**
     * 요청의 임시 근거를 나누어 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 임시 근거 목록(ID 순)
     */
    public List<TempEvidence> findAll(long requestId, int limit, int offset) {
        // 해당 요청의 임시 근거를 ID 순으로 나누어 가져온다.
        return jdbc.query("SELECT * FROM temp_evidence WHERE request_id = ? ORDER BY id LIMIT ? OFFSET ?",
                rowMapper(TempEvidence.class), requestId, limit, offset);
    }

    /**
     * 같은 근거가 이미 있으면 그 ID를 반환하고, 없으면 저장한다. 같은 조회를 반복해도 근거가 늘어나지 않는다.
     *
     * @param e 저장할 근거. 수집 시각만 다르면 같은 근거로 본다
     * @return 임시 근거 ID
     * @throws RequestAccessException 출처로 사용할 수 없는 프로그램이나 확정 관계인 경우
     */
    public long insertIfAbsent(TempEvidence e) {
        // 내용과 출처, 출처의 지문이 모두 같고 아직 유효한 근거를 찾는다. IS는 =와 달리 NULL끼리도 같다고 본다.
        return jdbc.queryForList("""
                SELECT id FROM temp_evidence
                WHERE request_id = ? AND type = ? AND source = ? AND content = ? AND validity_status = 'VALID'
                AND source_target_id IS ? AND source_program_id IS ? AND source_relationship_id IS ?
                AND source_temp_relationship_id IS ? AND source_metadata_hash IS ? AND source_direct_hash IS ?
                AND source_coverage_hash IS ? ORDER BY id LIMIT 1""", Long.class,
                params(e.requestId(), e.type(), e.source(), e.content(), e.sourceTargetId(), e.sourceProgramId(),
                        e.sourceRelationshipId(), e.sourceTempRelationshipId(), e.sourceMetadataHash(),
                        e.sourceDirectHash(), e.sourceCoverageHash()))
                .stream().findFirst().orElseGet(() -> insert(e));
    }

    /**
     * 출처로 임시 근거를 골라 나누어 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 출처 대상 ID. null이면 제한하지 않는다
     * @param programId 출처 프로그램 ID. null이면 제한하지 않는다
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 임시 근거 목록(ID 순)
     */
    public List<TempEvidence> findBySource(long requestId, Long targetId, Long programId, int limit, int offset) {
        // 전달하지 않은(NULL) 조건은 항상 참이 되어 적용되지 않는다.
        return jdbc.query("""
                SELECT * FROM temp_evidence
                WHERE request_id = ?1 AND (?2 IS NULL OR source_target_id = ?2) AND (?3 IS NULL OR source_program_id = ?3)
                ORDER BY id LIMIT ?4 OFFSET ?5""",
                rowMapper(TempEvidence.class), requestId, targetId, programId, limit, offset);
    }

    /**
     * 대상이 프로그램의 관련 경로라고 확인한 유효한 근거를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 관련 경로의 대상 ID
     * @param programId 프로그램 ID
     * @return 임시 근거 목록(ID 순)
     */
    public List<TempEvidence> findRelatedPaths(long requestId, long targetId, long programId) {
        // 대상과 프로그램이 모두 출처인 관련 경로 근거만 가져온다.
        return jdbc.query("""
                SELECT * FROM temp_evidence
                WHERE request_id = ? AND source_target_id = ? AND source_program_id = ?
                AND type = 'RELATED_PATH' AND validity_status = 'VALID' ORDER BY id""",
                rowMapper(TempEvidence.class), requestId, targetId, programId);
    }

    /**
     * 임시 관계를 출처로 하는 유효한 근거를 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param relationshipId 임시 관계 ID
     * @return 가장 최근에 저장한 근거. 없으면 빈 값
     */
    public Optional<TempEvidence> findByRelationship(long requestId, long relationshipId) {
        // 관계가 바뀌어 무효가 된 근거는 제외하고 마지막 것만 가져온다.
        return jdbc.query("""
                SELECT * FROM temp_evidence
                WHERE request_id = ? AND source_temp_relationship_id = ? AND validity_status = 'VALID'
                ORDER BY id DESC LIMIT 1""",
                rowMapper(TempEvidence.class), requestId, relationshipId).stream().findFirst();
    }
}
