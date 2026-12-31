package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.KnownProgram;
import com.aiagent.core.model.Program;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 프로그램 식별자의 임시 등록과 조회. 다른 요청이 등록한 임시 프로그램은 보이지 않는다. */
@Repository
public class ProgramRepository {

    // 요청에서 사용할 수 있는 프로그램의 조건: 확정되었거나 해당 요청이 직접 등록한 것
    private static final String VISIBLE = "(registration_status = 'CONFIRMED' OR created_request_id = ?)";

    private final JdbcTemplate jdbc;

    public ProgramRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 새로 발견한 프로그램을 임시 상태로 등록한다.
     *
     * @param requestId 프로그램을 발견한 요청 ID
     * @param name 프로그램 이름
     * @return 새로 발급된 프로그램 ID
     */
    public long insertProvisional(long requestId, String name) {
        // 임시 상태의 프로그램을 추가하고, 자동 발급된 ID를 바로 돌려받는다(RETURNING).
        return jdbc.queryForObject("""
                INSERT INTO program (name, created_request_id, registration_status)
                VALUES (?, ?, 'PROVISIONAL') RETURNING id""", Long.class, name, requestId);
    }

    /**
     * 요청에서 사용할 수 있는 프로그램을 조회한다. 확정 프로그램과 해당 요청이 등록한 임시 프로그램만 해당한다.
     *
     * @param requestId 분석 요청 ID
     * @param programId 프로그램 ID
     * @return 프로그램. 없거나 사용할 수 없으면 빈 값
     */
    public Optional<Program> findVisible(long requestId, long programId) {
        // ID가 같고 요청에서 사용할 수 있는(VISIBLE) 프로그램만 가져온다.
        return jdbc.query("SELECT * FROM program WHERE id = ? AND " + VISIBLE,
                rowMapper(Program.class), programId, requestId).stream().findFirst();
    }

    /**
     * 이름이 같은 프로그램을 조회한다.
     * 이름이 같아도 동일 프로그램이라고 단정할 수 없으므로 모든 후보를 반환한다.
     *
     * @param requestId 분석 요청 ID
     * @param name 찾을 프로그램 이름(정확히 일치)
     * @return 요청에서 사용할 수 있는 프로그램 목록
     */
    public List<Program> findVisibleByName(long requestId, String name) {
        // 이름이 정확히 같고 요청에서 사용할 수 있는 프로그램을 모두 가져온다.
        return jdbc.query("SELECT * FROM program WHERE name = ? AND " + VISIBLE + " ORDER BY id",
                rowMapper(Program.class), name, requestId);
    }

    /**
     * 설치 목록과 비교할 프로그램을 모두 조회한다. 확정 프로그램과 해당 요청이 이미 관찰한 임시 프로그램만 해당한다.
     *
     * @param requestId 분석 요청 ID
     * @return 프로그램과 확정 설치 정보(ID 순)
     */
    public List<KnownProgram> findKnown(long requestId) {
        // 확정 설치 정보(m)와 이 요청의 관찰값(o)을 붙인다(LEFT JOIN). 없는 쪽은 NULL이 되고 프로그램은 빠지지 않는다.
        // 등록 위치는 확정 정보를 우선하고, 아직 확정되지 않은 프로그램은 이 요청의 관찰값을 사용한다(COALESCE).
        return jdbc.query("""
                SELECT p.id AS program_id, COALESCE(m.registrations, o.registrations) AS registrations,
                    m.version, m.install_location, m.installation_status
                FROM program p LEFT JOIN program_metadata m ON m.program_id = p.id
                LEFT JOIN temp_program_observation o ON o.program_id = p.id AND o.request_id = ?1
                WHERE p.registration_status = 'CONFIRMED' OR (p.created_request_id = ?1 AND o.registrations IS NOT NULL)
                ORDER BY p.id""", rowMapper(KnownProgram.class), requestId);
    }

    /**
     * 요청에서 사용할 수 있는 프로그램인지 검사한다.
     *
     * @param requestId 분석 요청 ID
     * @param programId 프로그램 ID
     * @throws RequestAccessException 사용할 수 없는 프로그램인 경우
     */
    public void requireVisible(long requestId, long programId) {
        if (findVisible(requestId, programId).isEmpty()) {
            throw new RequestAccessException("요청에서 사용할 수 없는 프로그램입니다: " + programId);
        }
    }

    /**
     * 현재 요청의 설치 목록 관찰값이 있는 프로그램을 이름 순으로 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param search 이름에 포함된 검색어. null이면 전체
     * @param limit 최대 조회 개수
     * @param offset 앞에서 건너뛸 개수
     * @return 프로그램 목록. 설치된 것으로 확인하지 못한 프로그램도 포함한다
     */
    public List<Program> findObserved(long requestId, String search, int limit, int offset) {
        // 이 요청의 관찰값(o)이 있는 프로그램만 남긴다. instr은 검색어가 처음 나오는 위치이며 없으면 0이다.
        // LIKE와 달리 %나 _를 특별한 문자로 취급하지 않는다.
        return jdbc.query("""
                SELECT p.* FROM program p JOIN temp_program_observation o ON o.program_id = p.id
                WHERE o.request_id = ?1 AND (?2 IS NULL OR instr(lower(p.name), lower(?2)) > 0)
                ORDER BY lower(p.name), p.id LIMIT ?3 OFFSET ?4""",
                rowMapper(Program.class), requestId, search, limit, offset);
    }
}
