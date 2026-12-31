package com.aiagent.application.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 대상과 프로그램 식별자의 확정 승격 및 삭제 대상 처리. 확정 트랜잭션 안에서 호출해야 한다. */
@Repository
public class IdentifierRepository {

    private final JdbcTemplate jdbc;

    public IdentifierRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 해당 요청이 등록한 임시 대상을 확정 상태로 승격한다.
     *
     * @param requestId 대상을 등록한 요청 ID
     * @param targetId 대상 ID
     * @return 승격했으면 true. 다른 요청의 대상이거나 임시 상태가 아니면 false
     */
    public boolean promoteTarget(long requestId, long targetId) {
        // 이 요청이 등록한 임시 대상만 확정으로 바꾼다. 확정 대상은 소유 요청이 없어야 하므로 created_request_id를 비운다.
        return jdbc.update("""
                UPDATE target SET registration_status = 'CONFIRMED', created_request_id = NULL
                WHERE id = ? AND created_request_id = ? AND registration_status = 'PROVISIONAL'""",
                targetId, requestId) == 1;
    }

    /**
     * 해당 요청이 등록한 임시 프로그램을 확정 상태로 승격한다.
     *
     * @param requestId 프로그램을 등록한 요청 ID
     * @param programId 프로그램 ID
     * @return 승격했으면 true. 다른 요청의 프로그램이거나 임시 상태가 아니면 false
     */
    public boolean promoteProgram(long requestId, long programId) {
        // 이 요청이 등록한 임시 프로그램만 확정으로 바꾸고 소유 요청(created_request_id)을 비운다.
        return jdbc.update("""
                UPDATE program SET registration_status = 'CONFIRMED', created_request_id = NULL
                WHERE id = ? AND created_request_id = ? AND registration_status = 'PROVISIONAL'""",
                programId, requestId) == 1;
    }

    /**
     * 새로 승격한 대상에 이번 요청에서 확인한 저장 장치의 식별값을 기록한다. 기존 확정 대상에는 사용하지 않는다.
     * 식별값이 없는 기존 대상이 같은 장치의 것이라고 볼 근거가 없기 때문이다.
     *
     * @param requestId 대상을 관찰한 요청 ID
     * @param targetId 승격한 대상 ID
     */
    public void saveVolume(long requestId, long targetId) {
        // 이 요청의 관찰값에 있는 장치 식별값을 대상에 복사한다. 관찰값이 없으면 NULL이 된다.
        jdbc.update("""
                UPDATE target SET volume_id = (SELECT m.volume_id FROM temp_target_metadata m
                    WHERE m.request_id = ?1 AND m.target_id = ?2)
                WHERE id = ?2 AND registration_status = 'CONFIRMED'""", requestId, targetId);
    }

    /**
     * 부모가 비어 있는 확정 대상에 새로 확인된 확정 부모를 연결한다.
     *
     * @param targetId 부모를 연결할 대상 ID
     * @param parentId 부모가 될 대상 ID
     * @return 연결했으면 true. 이미 부모가 있거나 둘 중 하나가 확정 상태가 아니면 false
     */
    public boolean linkParent(long targetId, long parentId) {
        // 대상(?2)의 부모를 ?1로 바꾼다. 다음 조건이 모두 맞을 때만 바뀐다.
        // - id <> ?1: 자기 자신을 부모로 지정하지 않는다.
        // - parent_id IS NULL: 아직 부모가 없고, 확정된 대상이다.
        // - EXISTS (...): 부모로 지정할 대상이 실제로 있고 확정 상태이다.
        return jdbc.update("""
                UPDATE target SET parent_id = ?1
                WHERE id = ?2 AND id <> ?1 AND parent_id IS NULL AND registration_status = 'CONFIRMED'
                AND EXISTS (SELECT 1 FROM target p WHERE p.id = ?1 AND p.registration_status = 'CONFIRMED')""",
                parentId, targetId) == 1;
    }

    /**
     * 삭제 또는 유형 교체가 확인된 확정 대상과 저장된 모든 하위 경로를 RETIRING으로 변경한다.
     * parent_id가 비어 있는 하위 대상도 포함하도록 경로 접두어로 찾는다.
     *
     * @param targetId 삭제가 확인된 최상위 대상 ID
     * @return 변경한 대상 수(하위 포함)
     */
    public int retireTargetTree(long targetId) {
        // 대상 자신과 그 아래의 모든 확정 대상을 삭제 예정(RETIRING)으로 바꾼다.
        // 1) WITH root: 기준 대상의 ID와 "경로\"(prefix)를 구해 root라는 이름의 임시 결과로 둔다.
        //    CASE는 if문과 같다. 경로가 이미 \로 끝나면 그대로 쓰고, 아니면 끝에 \를 붙인다(||는 문자열 연결).
        // 2) UPDATE: 자기 자신이거나, 경로의 앞부분(substr)이 prefix와 같은 대상의 상태를 바꾼다.
        // 예: 기준이 "C:\old"이면 "C:\old\a.txt"는 바뀌고, 이름만 비슷한 "C:\old2"는 바뀌지 않는다.
        return jdbc.update("""
                WITH root AS MATERIALIZED (
                    SELECT id, CASE WHEN absolute_path LIKE '%\\' THEN absolute_path ELSE absolute_path || '\\' END AS prefix
                    FROM target WHERE id = ? AND registration_status = 'CONFIRMED')
                UPDATE target SET registration_status = 'RETIRING'
                WHERE registration_status = 'CONFIRMED' AND EXISTS (
                    SELECT 1 FROM root WHERE root.id = target.id
                    OR substr(target.absolute_path, 1, length(root.prefix)) = root.prefix)""", targetId);
    }

    /**
     * RETIRING 상태인 모든 대상을 삭제한다. 확정 참조가 남아 있으면 FK가 차단하므로 먼저 제거해야 한다.
     *
     * @return 삭제한 대상 수
     */
    public int deleteRetiringTargets() {
        // RETIRING 상태의 대상을 모두 삭제한다.
        return jdbc.update("DELETE FROM target WHERE registration_status = 'RETIRING'");
    }
}
