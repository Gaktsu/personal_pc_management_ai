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
}
