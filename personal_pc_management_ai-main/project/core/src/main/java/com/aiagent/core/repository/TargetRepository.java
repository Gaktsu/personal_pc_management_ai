package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetType;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 대상 식별자의 임시 등록과 요청 범위 조회. 확정 승격과 삭제는 application이 담당한다. */
@Repository
public class TargetRepository {

    private final JdbcTemplate jdbc;

    public TargetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 새로 발견한 파일이나 폴더를 임시 상태로 등록한다.
     *
     * @param requestId 대상을 발견한 요청 ID
     * @param parentId 부모 대상 ID. 없으면 null. 확정 대상이거나 같은 요청이 등록한 임시 대상이어야 한다
     * @param name 파일 또는 폴더 이름
     * @param type 파일 또는 폴더 구분
     * @param absolutePath 정규화된 절대 경로
     * @return 새로 발급된 대상 ID
     * @throws RequestAccessException 부모로 사용할 수 없는 대상인 경우
     */
    public long insertProvisional(long requestId, Long parentId, String name, TargetType type, String absolutePath) {
        // VALUES 대신 SELECT를 써서 WHERE 조건에 맞을 때만 추가한다. ?1은 부모 ID, ?4는 요청 ID이다.
        // - ?1 IS NULL: 부모가 없는 대상이면 바로 추가한다.
        // - EXISTS (...): 부모가 있으면, 그 부모가 확정되었거나 이 요청이 등록한 대상인지 확인한다.
        // 추가되면 RETURNING이 새 ID를 돌려주고, 조건에 맞지 않으면 추가되지 않아 결과가 비어 있다.
        return jdbc.queryForList("""
                INSERT INTO target (parent_id, name, type, registration_status, created_request_id, absolute_path)
                SELECT ?1, ?2, ?3, 'PROVISIONAL', ?4, ?5
                WHERE ?1 IS NULL OR EXISTS (
                    SELECT 1 FROM target p WHERE p.id = ?1
                    AND (p.registration_status = 'CONFIRMED' OR p.created_request_id = ?4))
                RETURNING id""", Long.class, params(parentId, name, type, requestId, absolutePath))
                .stream().findFirst()
                .orElseThrow(() -> new RequestAccessException("부모로 사용할 수 없는 대상입니다: " + parentId));
    }

    /**
     * 요청에 허용된 대상을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param targetId 대상 ID
     * @return 대상. 없거나 허용되지 않은 대상이면 빈 값
     */
    public Optional<Target> findInRequest(long requestId, long targetId) {
        // 대상(t)과 요청의 허용 목록(rt)을 대상 ID가 같은 것끼리 연결한다(JOIN).
        // 허용 목록에 없는 대상은 연결될 짝이 없어 결과에서 빠진다.
        return jdbc.query("""
                SELECT t.* FROM target t JOIN request_target rt ON rt.target_id = t.id
                WHERE rt.request_id = ? AND t.id = ?""", rowMapper(Target.class), requestId, targetId)
                .stream().findFirst();
    }

    /**
     * 요청에 허용된 하위 대상을 용량이 큰 순서로 조회한다. 용량 미확인 대상은 마지막에 둔다.
     *
     * @param requestId 분석 요청 ID
     * @param parentId 상위 폴더의 대상 ID
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 바로 아래 하위 대상 목록
     */
    public List<Target> findChildrenInRequest(long requestId, long parentId, int limit, int offset) {
        // JOIN: 허용 목록(rt)에 있는 대상만 남긴다.
        // LEFT JOIN: 용량을 알기 위해 관찰값(m)을 붙인다. 관찰값이 아직 없는 대상도 빠지지 않고, 그때 용량은 NULL이 된다.
        // ORDER BY: 용량이 큰 순서(DESC)로 정렬하고, 용량을 모르는(NULL) 대상은 맨 뒤에 둔다(NULLS LAST).
        return jdbc.query("""
                SELECT t.* FROM target t JOIN request_target rt ON rt.target_id = t.id
                LEFT JOIN temp_target_metadata m ON m.request_id = rt.request_id AND m.target_id = t.id
                WHERE rt.request_id = ? AND t.parent_id = ?
                ORDER BY m.size_bytes DESC NULLS LAST, t.id LIMIT ? OFFSET ?""",
                rowMapper(Target.class), requestId, parentId, limit, offset);
    }

    /**
     * 경로로 확정 대상을 찾는다. 요청 범위를 검사하지 않는다.
     *
     * @param absolutePath 정규화된 절대 경로
     * @return 확정 대상. 없으면 빈 값
     */
    public Optional<Target> findConfirmedByPath(String absolutePath) {
        // 경로가 같은 확정 대상을 가져온다. 확정 경로는 중복될 수 없어 최대 한 건이다.
        return jdbc.query("SELECT * FROM target WHERE absolute_path = ? AND registration_status = 'CONFIRMED'",
                rowMapper(Target.class), absolutePath).stream().findFirst();
    }

    /**
     * 경로로 해당 요청이 등록한 임시 대상을 찾는다.
     *
     * @param requestId 분석 요청 ID
     * @param absolutePath 정규화된 절대 경로
     * @return 임시 대상. 없으면 빈 값
     */
    public Optional<Target> findProvisionalByPath(long requestId, String absolutePath) {
        // 해당 요청이 등록한 임시 대상 중 경로가 같은 것을 가져온다.
        return jdbc.query("""
                SELECT * FROM target
                WHERE created_request_id = ? AND absolute_path = ? AND registration_status = 'PROVISIONAL'""",
                rowMapper(Target.class), requestId, absolutePath).stream().findFirst();
    }

    /**
     * 이번 요청에서 범위 밖 관련 경로로 승인한 디렉토리와 그 하위 대상을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param absolutePath 승인한 디렉토리의 정규화된 절대 경로
     * @return 이미 등록된 확장 대상 목록
     */
    public List<Target> findExpansionTree(long requestId, String absolutePath) {
        // 경로가 같거나, 앞부분이 "경로\"와 같은 확장 대상만 가져온다.
        return jdbc.query("""
                SELECT t.* FROM target t JOIN request_target rt ON rt.target_id = t.id
                WHERE rt.request_id = ?1 AND rt.scope_type = 'APPROVED_EXPANSION'
                AND (t.absolute_path = ?2 OR substr(t.absolute_path, 1, length(?2) + 1) = ?2 || '\\')""",
                rowMapper(Target.class), requestId, absolutePath);
    }
}
