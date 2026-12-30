package com.aiagent.core.repository;

import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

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
}
