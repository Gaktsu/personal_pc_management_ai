package com.aiagent.application.repository;

import static com.aiagent.core.database.SqlValues.params;
import static com.aiagent.core.database.SqlValues.rowMapper;

import java.util.List;
import java.util.Optional;

import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 초기 탐색 결과의 기록에만 필요한 조회와 임시 데이터 변경. 확정 데이터는 변경하지 않는다. */
@Repository
public class ScanRecordRepository {

    private final JdbcTemplate jdbc;

    public ScanRecordRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 탐색 범위 안에 이미 확정되어 있는 파일의 경로를 조회한다.
     *
     * @param root 탐색 시작 경로
     * @return 확정 파일의 절대 경로 목록
     */
    public List<String> findConfirmedFilePaths(String root) {
        // 경로의 앞부분(substr)이 "시작 경로\"와 같은 확정 파일을 찾는다. LIKE는 _와 %를 특수 문자로 해석하므로 쓰지 않는다.
        return jdbc.queryForList("""
                SELECT absolute_path FROM target
                WHERE registration_status = 'CONFIRMED' AND type = 'FILE'
                AND (absolute_path = ?1 OR substr(absolute_path, 1, length(?2)) = ?2)""",
                String.class, root, prefix(root));
    }

    /**
     * 요청이 등록한 임시 대상에 부모를 연결한다. 하위 항목이 상위 디렉토리보다 먼저 기록되므로 나중에 연결한다.
     *
     * @param requestId 분석 요청 ID
     * @param parentId 부모 대상 ID
     * @param childIds 부모를 연결할 임시 대상 ID 목록
     */
    public void linkParent(long requestId, long parentId, List<Long> childIds) {
        for (long childId : childIds) {
            // 이 요청이 등록했고 아직 확정되지 않은 대상만 바꾼다.
            jdbc.update("""
                    UPDATE target SET parent_id = ?
                    WHERE id = ? AND created_request_id = ? AND registration_status = 'PROVISIONAL'""",
                    parentId, childId, requestId);
        }
    }

    /**
     * 디렉토리의 하위에 기록한 관찰값, 허용 목록, 임시 대상을 지운다. 디렉토리 자신과 확정 대상은 지우지 않는다.
     *
     * @param requestId 분석 요청 ID
     * @param directory 하위 기록을 지울 디렉토리의 절대 경로
     */
    public void discardBelow(long requestId, String directory) {
        String prefix = prefix(directory);
        // 허용 목록의 행을 지우면 이를 참조하는 관찰값도 함께 지워진다(ON DELETE CASCADE).
        jdbc.update("""
                DELETE FROM request_target WHERE request_id = ?1 AND target_id IN (
                    SELECT t.id FROM target t JOIN request_target rt ON rt.target_id = t.id
                    WHERE rt.request_id = ?1 AND substr(t.absolute_path, 1, length(?2)) = ?2)""", requestId, prefix);
        // 이 요청이 등록한 임시 대상만 지운다.
        jdbc.update("""
                DELETE FROM target WHERE created_request_id = ?1 AND registration_status = 'PROVISIONAL'
                AND substr(absolute_path, 1, length(?2)) = ?2""", requestId, prefix);
    }

    /**
     * 탐색 범위 안의 확정 대상 중 이번 요청에서 관찰값을 기록하지 못한 대상을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param root 탐색 시작 경로
     * @return 대상 목록. 상위 디렉토리가 하위보다 먼저 나온다
     */
    public List<Target> findUnobservedConfirmed(long requestId, String root) {
        // NOT EXISTS: 이 요청의 관찰값이 없는 대상만 남긴다. 상위 경로는 항상 하위 경로보다 짧으므로 길이로 정렬한다.
        return jdbc.query("""
                SELECT t.* FROM target t WHERE t.registration_status = 'CONFIRMED'
                AND (t.absolute_path = ?2 OR substr(t.absolute_path, 1, length(?3)) = ?3)
                AND NOT EXISTS (SELECT 1 FROM temp_target_metadata m WHERE m.request_id = ?1 AND m.target_id = t.id)
                ORDER BY length(t.absolute_path), t.id""", rowMapper(Target.class), requestId, root, prefix(root));
    }

    /**
     * 경로로 이번 요청의 관찰값을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param path 절대 경로
     * @return 관찰값. 없으면 빈 값
     */
    public Optional<TargetObservation> findObservation(long requestId, String path) {
        // 관찰값(m)에 대상(t)을 연결해 경로로 찾는다. 삭제로 기록한 대상은 현재 존재하는 것이 아니므로 제외한다.
        return jdbc.query("""
                SELECT m.* FROM target t JOIN temp_target_metadata m ON m.target_id = t.id
                WHERE m.request_id = ? AND t.absolute_path = ? AND m.change_status <> 'DELETED_CONFIRMED'""",
                rowMapper(TargetObservation.class), requestId, path).stream().findFirst();
    }

    /**
     * 이번 요청에서 관찰하지 못한 확정 대상 중 지금 연결된 장치에서 확정했다고 볼 수 없는 대상을 조회한다.
     *
     * @param requestId 분석 요청 ID
     * @param root 탐색 시작 경로
     * @param volumeId 지금 연결된 장치의 식별값. 확인하지 못했으면 null이며 모든 대상이 해당한다
     * @return 대상의 절대 경로 목록
     */
    public List<String> findUnobservedOnOtherVolume(long requestId, String root, String volumeId) {
        // IS NOT은 <>와 달리 저장된 식별값이 NULL이어도 "다르다"로 판단한다.
        return jdbc.queryForList("""
                SELECT t.absolute_path FROM target t WHERE t.registration_status = 'CONFIRMED'
                AND (t.absolute_path = ?2 OR substr(t.absolute_path, 1, length(?3)) = ?3)
                AND (?4 IS NULL OR t.volume_id IS NOT ?4)
                AND NOT EXISTS (SELECT 1 FROM temp_target_metadata m WHERE m.request_id = ?1 AND m.target_id = t.id)""",
                String.class, params(requestId, root, prefix(root), volumeId));
    }

    /**
     * 이번 요청의 모든 관찰값에 탐색한 장치의 식별값을 기록한다. 확정할 때와 같은 장치인지 확인할 수 없는 확정 대상은
     * 비교 결과를 믿을 수 없으므로 변경 상태를 UNKNOWN으로 바꾼다.
     *
     * @param requestId 분석 요청 ID
     * @param volumeId 장치 식별값. 확인하지 못했으면 null
     */
    public void saveVolume(long requestId, String volumeId) {
        jdbc.update("UPDATE temp_target_metadata SET volume_id = ? WHERE request_id = ?", params(volumeId, requestId));
        // IS NOT은 <>와 달리 저장된 식별값이 NULL이어도 "다르다"로 판단한다.
        jdbc.update("""
                UPDATE temp_target_metadata SET change_status = 'UNKNOWN'
                WHERE request_id = ?1 AND change_status <> 'DELETED_CONFIRMED' AND target_id IN (
                    SELECT rt.target_id FROM request_target rt JOIN target t ON t.id = rt.target_id
                    WHERE rt.request_id = ?1 AND t.registration_status = 'CONFIRMED'
                    AND (?2 IS NULL OR t.volume_id IS NOT ?2))""", params(requestId, volumeId));
    }

    /**
     * 확정 대상의 경로 중 시작 경로와 대소문자만 다른 부분을 찾는다. 예: 시작 경로가 C:\data일 때 C:\Data
     *
     * @param root 탐색 시작 경로
     * @return 대소문자만 다른 경로 목록. 실제로 같은 디렉토리인지는 확인하지 않는다
     */
    public List<String> findOtherSpellings(String root) {
        // 확정 경로에서 시작 경로와 길이가 같은 앞부분을 중복 없이 가져온다. 바로 뒤가 끝이거나 \인 것만 온전한 경로이다.
        // SQLite는 영문이 아닌 글자의 대소문자를 비교하지 못하므로 비교는 Java에서 한다.
        return jdbc.queryForList("""
                SELECT DISTINCT substr(absolute_path, 1, length(?1)) FROM target
                WHERE registration_status = 'CONFIRMED' AND length(absolute_path) >= length(?1)
                AND substr(absolute_path, length(?1) + 1, 1) IN ('', '\\')""", String.class, root).stream()
                .filter(path -> path.equalsIgnoreCase(root) && !path.equals(root)).toList();
    }

    private static String prefix(String directory) {
        return directory.endsWith("\\") ? directory : directory + "\\";
    }
}
