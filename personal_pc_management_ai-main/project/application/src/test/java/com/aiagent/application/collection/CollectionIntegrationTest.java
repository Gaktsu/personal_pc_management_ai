package com.aiagent.application.collection;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

import com.aiagent.application.finalization.RequestResultView;
import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.scan.SafetyScanPolicy;
import com.aiagent.core.scan.ScanDecision;
import com.aiagent.core.scan.ScanPolicy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * 탐색부터 확정까지의 전체 흐름을 실제 폴더와 임시 DB로 확인한다. 단계별 실제 값은 테스트 출력에 남긴다.
 * Claude Code의 분석 결과는 {@link #analyzeSelected}가 만드는 테스트 데이터로 대체한다.
 */
@EnabledOnOs(OS.WINDOWS)
class CollectionIntegrationTest extends CollectionTestSupport {

    private static final long MIN_SIZE = 1000;

    /** 테스트 폴더의 system 디렉토리를 시스템 보호 대상으로 취급한다. */
    private final Function<Path, ScanPolicy> protectSystem = start -> {
        ScanPolicy safety = SafetyScanPolicy.forStoredRoot(start);
        return path -> path.startsWith(start.resolve("system")) ? ScanDecision.PROTECTED : safety.inspect(path);
    };

    private Path start;
    private SelectionResult selected;

    @BeforeEach
    void createFiles(TestInfo test) {
        report("## " + test.getDisplayName());
        clearConfirmedData();
        start = root;
        write("media/raw/r.bin", 3000);
        write("media/video.bin", 5000);
        write("app/cache/c.bin", 2000);
        write("docs/d.bin", 500);
        write("system/s.bin", 9000);
    }

    @Test
    void s01_최초_탐색과_선별() {
        RequestResultView view = runAll("최초");

        assertThat(selectedPaths()).containsExactly("media", "app");
        assertThat(decision("docs")).isEqualTo(TargetSelection.BELOW_MINIMUM);
        assertThat(decision("system")).isEqualTo(TargetSelection.PROTECTED);
        assertThat(decision("app/cache")).isEqualTo(TargetSelection.COVERED_BY_PARENT);
        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(validity("media")).isEqualTo("VALID");
        assertThat(data.count("target", "volume_id IS NULL AND substr(absolute_path, 1, ?) = ?", absolute("").length(),
                absolute(""))).as("모든 확정 대상에 장치를 기록한다").isZero();
    }

    @Test
    void s02_변경_없이_다시_탐색() {
        runAll("최초");
        runAll("재탐색");

        assertThat(changes).hasSize(7).allSatisfy((path, change) -> assertThat(change).isEqualTo("UNCHANGED"));
        assertThat(selectedPaths()).isEmpty();
        assertThat(decision("media")).isEqualTo(TargetSelection.REUSED);
        assertThat(decision("app")).isEqualTo(TargetSelection.REUSED);
    }

    @Test
    void s03_신규_파일과_디렉토리() {
        runAll("최초");
        write("app/new.bin", 100);
        write("games/g.bin", 4000);
        runAll("생성 후");

        assertThat(changes).containsEntry("games", "NEW_OBSERVATION").containsEntry("app", "CHANGED")
                .containsEntry("", "CHANGED").containsEntry("app/cache", "UNCHANGED").containsEntry("media", "UNCHANGED");
        assertThat(selectedPaths()).containsExactly("games", "app");
        assertThat(decision("media")).isEqualTo(TargetSelection.REUSED);
    }

    @Test
    void s04_파일_크기_변경() {
        runAll("최초");
        write("media/raw/r.bin", 3500);
        runAll("변경 후");

        assertThat(changes).containsEntry("media/raw", "CHANGED").containsEntry("media", "CHANGED")
                .containsEntry("app", "UNCHANGED");
        assertThat(selectedPaths()).containsExactly("media");
        assertThat(decision("app")).isEqualTo(TargetSelection.REUSED);
        assertThat(confirmedSize("media")).isEqualTo(8500);
    }

    @Test
    void s05_디렉토리_삭제() throws IOException {
        runAll("최초");
        deleteTree(root.resolve("app"));
        runAll("삭제 후");

        assertThat(changes).containsEntry("app", "DELETED_CONFIRMED").doesNotContainKey("app/cache")
                .containsEntry("media", "UNCHANGED");
        assertThat(isRegistered("app")).isFalse();
        assertThat(isRegistered("app/cache")).isFalse();
        assertThat(data.count("analysis_result", "target_id NOT IN (SELECT id FROM target)")).isZero();
    }

    @Test
    void s06_최소_용량_미만으로_감소() {
        runAll("최초");
        write("app/cache/c.bin", 400);
        RequestResultView view = runAll("감소 후");

        assertThat(changes).containsEntry("app", "CHANGED");
        assertThat(decision("app")).isEqualTo(TargetSelection.BELOW_MINIMUM);
        assertThat(selectedPaths()).isEmpty();
        assertThat(confirmedSize("app")).isEqualTo(400);
        assertThat(validity("app")).isEqualTo("NEEDS_REVIEW");
        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
    }

    @Test
    void s07_접근_실패() throws IOException {
        runAll("최초");
        RequestResultView[] view = new RequestResultView[1];
        withListingDenied(root.resolve("media/raw"), () -> view[0] = runAll("접근 거부"));

        assertThat(changes).containsEntry("media/raw", "UNKNOWN").containsEntry("media", "UNKNOWN")
                .containsEntry("app", "UNCHANGED").doesNotContainValue("DELETED_CONFIRMED");
        assertThat(decision("media")).isEqualTo(TargetSelection.NOT_OBSERVED);
        assertThat(decision("app")).isEqualTo(TargetSelection.REUSED);
        assertThat(confirmedSize("media")).isEqualTo(8000);
        assertThat(view[0].completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);

        runAll("권한 복구");
        assertThat(changes.values()).containsOnly("UNCHANGED");
    }

    @Test
    void s08_시스템_보호_대상() {
        runAll("최초");
        write("system/s.bin", 9500);
        runAll("보호 대상 변경");

        assertThat(changes).containsEntry("system", "CHANGED");
        assertThat(decision("system")).isEqualTo(TargetSelection.PROTECTED);
        assertThat(selectedPaths()).isEmpty();
        assertThat(data.count("analysis_result", "target_id = ?", target("system"))).isZero();
    }

    @Test
    void s09_사용자_중단() throws IOException {
        runAll("최초");
        write("app/cache/c.bin", 7777);
        write("games/g.bin", 4000);
        deleteTree(root.resolve("docs"));
        // 한 번에 저장하는 수(500)보다 많은 폴더를 먼저 탐색해, 일부가 실제로 저장된 뒤 중단되게 한다.
        for (int i = 0; i < 700; i++) {
            write("bulk/d" + i + "/a.bin", 1);
        }
        var before = confirmedData();

        CollectionResult result = collectWith(root, MIN_SIZE, from -> {
            ScanPolicy policy = protectSystem.apply(from);
            return path -> {
                if (path.endsWith("media")) {
                    // 취소 확인 간격보다 오래 기다린다.
                    control.requestCancel(request, Instant.now());
                    pause();
                }
                return policy.inspect(path);
            };
        });
        long temporary = data.count("temp_target_metadata", "request_id = ?", request);
        RequestResultView view = finalization.cancel(request);

        assertThat(result.cancelled()).isTrue();
        assertThat(temporary).isBetween(500L, 707L);
        assertThat(view.completion()).isEqualTo(Completion.CANCELLED);
        assertThat(confirmedData()).isEqualTo(before);
        assertNoTemporaryData();
        report("중단: cancelled=" + result.cancelled() + " 중단 시 임시 관찰값=" + temporary + " 종료=" + view.completion()
                + " 확정 DB 변경 없음");
    }

    @Test
    void s10a_다른_장치가_연결되면_겹치지_않는_대상을_삭제하지_않고_원래_장치에서_다시_확인한다() throws Exception {
        write("disk1/photos/p.bin", 2000);
        write("disk1/shared/2020/a.bin", 1500);
        write("disk2/shared/b.bin", 3000);
        onDrive(drive -> {
            attach(drive, "disk1");
            runAll("장치 1");
            String volume = volumeOf("photos");
            var before = confirmedData();
            attach(drive, "disk2");
            RequestResultView view = runAll("장치 2");

            // 이름이 같은 최상위 폴더(shared)가 있어도 장치가 다르므로 삭제로 보지 않는다.
            assertThat(changes).containsEntry("photos", "UNKNOWN").containsEntry("shared/2020", "UNKNOWN");
            assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
            assertThat(isRegistered("shared/2020")).isTrue();
            assertThat(volumeOf("photos")).isEqualTo(volume);
            assertThat(validity("photos")).isEqualTo("VALID");
            assertThat(decision("shared")).isEqualTo(TargetSelection.VOLUME_UNVERIFIED);
            assertThat(selectedPaths()).isEmpty();
            assertThat(confirmedData()).as("다른 장치의 정보는 확정하지 않는다").isEqualTo(before);

            attach(drive, "disk1");
            runAll("장치 1 재연결");
            assertThat(changes.values()).containsOnly("UNCHANGED");
            assertThat(decision("photos")).isEqualTo(TargetSelection.REUSED);

            // 같은 장치에서는 드라이브의 유일한 최상위 폴더가 사라져도 삭제를 확인할 수 있다.
            deleteTree(this.root.resolve("disk1/photos"));
            deleteTree(this.root.resolve("disk1/shared"));
            runAll("장치 1에서 삭제");
            assertThat(changes).containsEntry("photos", "DELETED_CONFIRMED").containsEntry("shared", "DELETED_CONFIRMED");
            assertThat(isRegistered("photos")).isFalse();
        });
    }

    @Test
    void s10b_탐색_도중_장치가_바뀌거나_분리되면_삭제로_확정하지_않는다() throws Exception {
        write("disk1/a/a.bin", 2000);
        write("disk1/b/b.bin", 2000);
        write("disk2/c/c.bin", 2000);
        onDrive(drive -> {
            attach(drive, "disk1");
            runAll("장치 1");
            var before = confirmedData();
            for (String next : List.of("disk2", "")) {
                attach(drive, "disk1");
                boolean[] swapped = new boolean[1];
                runAll(next.isEmpty() ? "탐색 중 분리" : "탐색 중 교체", from -> {
                    ScanPolicy policy = SafetyScanPolicy.forStoredRoot(from);
                    return path -> {
                        if (path.endsWith("b") && !swapped[0]) {
                            swapped[0] = true;
                            attach(drive, next);
                        }
                        return policy.inspect(path);
                    };
                });
                assertThat(swapped[0]).isTrue();
                assertThat(changes.values()).doesNotContain("DELETED_CONFIRMED");
                assertThat(isRegistered("a")).isTrue();
                assertThat(isRegistered("b")).isTrue();
                assertThat(isRegistered("c")).as("장치를 확인하지 못한 새 대상").isFalse();
                assertThat(selectedPaths()).isEmpty();
                assertThat(confirmedData()).isEqualTo(before);
            }
        });
    }

    @Test
    void s10c_확정_당시의_장치를_모르거나_하위가_다른_장치의_것이면_삭제로_확정하지_않는다() throws IOException {
        runAll("최초");
        jdbc.update("UPDATE target SET volume_id = NULL WHERE id = ?", target("docs"));
        jdbc.update("UPDATE target SET volume_id = 'other' WHERE id = ?", target("app/cache"));
        deleteTree(root.resolve("docs"));
        deleteTree(root.resolve("app"));
        runAll("장치 불명");

        assertThat(changes).containsEntry("docs", "UNKNOWN").containsEntry("app", "UNKNOWN");
        assertThat(isRegistered("docs")).isTrue();
        assertThat(isRegistered("app/cache")).isTrue();
    }

    // ---- 공통 흐름 ------------------------------------------------------------------------------------

    /** 마지막 실행의 경로별 변경 상태 */
    private Map<String, String> changes;

    private RequestResultView runAll(String name) {
        return runAll(name, protectSystem);
    }

    /** 요청 생성, 탐색, 선별, 분석(테스트 데이터), 확정을 차례로 실행하고 단계마다 데이터의 분리를 확인한다. */
    private RequestResultView runAll(String name, Function<Path, ScanPolicy> policies) {
        var before = confirmedData();
        CollectionResult result = collectWith(start, MIN_SIZE, policies);
        report("[" + name + "] 파일=" + result.fileCount() + " 디렉토리=" + result.directoryCount() + " 실패="
                + result.failureCount() + " 시작 경로 문제=" + result.rootIssue());
        changes = new TreeMap<>();
        selected = select();
        jdbc.queryForList("SELECT t.absolute_path, m.* FROM temp_target_metadata m JOIN target t ON t.id = m.target_id"
                + " WHERE m.request_id = ? ORDER BY t.absolute_path", request).forEach(row -> {
            String path = relative((String) row.get("absolute_path"));
            changes.put(path, (String) row.get("change_status"));
            long id = ((Number) row.get("target_id")).longValue();
            report("  %-12s size=%s scan=%s coverage=%s change=%s volume=%s selection=%s".formatted(
                    path.isEmpty() ? "(시작)" : path, row.get("size_bytes"), row.get("scan_status"), row.get("coverage_status"),
                    row.get("change_status"), row.get("volume_id") == null ? "미확인" : "확인", selected.decisions().get(id)));
        });
        report("  선별 순서=" + selectedPaths());
        assertThat(confirmedData()).as("확정 전에는 확정 데이터를 바꾸지 않는다").isEqualTo(before);

        analyzeSelected();
        RequestResultView view = complete();
        assertNoTemporaryData();
        var after = confirmedData();
        before.forEach((table, rows) -> {
            if (!rows.equals(after.get(table))) {
                long same = rows.stream().filter(after.get(table)::contains).count();
                report("  확정 " + table + ": " + rows.size() + "행 -> " + after.get(table).size() + "행 (그대로 " + same + "행)");
            }
        });
        report("  종료=" + view.completion() + " 저장=" + view.storage());
        return view;
    }

    /** 선별된 대상마다 자신을 출처로 하는 근거와 분석 결과를, 전체에 대해 그룹이 없다는 보고를 제출한 상태를 만든다. */
    private void analyzeSelected() {
        if (selected.selected().isEmpty()) {
            return;
        }
        long report = jdbc.queryForObject("INSERT INTO temp_grouping_report (request_id, submitted_at, grouping_revision,"
                + " validation_status, submission_id, batch_id) VALUES (?, '2026-01-01T00:00:00Z', 0, 'PENDING', 'report', ?)"
                + " RETURNING id", Long.class, request, batches.findAll(request).getFirst().id());
        selected.selected().forEach(id ->
                jdbc.update("INSERT INTO temp_grouping_report_target VALUES (1, ?, ?, ?)", request, report, id));
        for (AnalysisBatch batch : batches.findAll(request)) {
            for (long target : batches.findTargetIds(request, batch.id())) {
                jdbc.update("UPDATE request_target SET analysis_status = 'COMPLETED' WHERE request_id = ? AND target_id = ?",
                        request, target);
                long evidence = jdbc.queryForObject("INSERT INTO temp_evidence (request_id, type, source, content,"
                        + " collected_at, source_target_id, source_metadata_hash, source_direct_hash, source_coverage_hash)"
                        + " SELECT request_id, 'METADATA', 's', 'c', '2026-01-01T00:00:00Z', target_id, metadata_hash,"
                        + " direct_metadata_hash, coverage_hash FROM temp_target_metadata"
                        + " WHERE request_id = ? AND target_id = ? RETURNING id", Long.class, request, target);
                long result = jdbc.queryForObject("INSERT INTO temp_analysis_result (purpose, decision_status,"
                        + " confirmed_facts, inference, analysis_scope, analyzed_at, review_status, analyzed_metadata_hash,"
                        + " analyzed_direct_hash, analyzed_coverage_hash, submission_id, batch_id, request_id, target_id)"
                        + " SELECT 'test', 'NOT_CANDIDATE', 'f', 'i', 's', '2026-01-01T00:00:00Z', 'PENDING_VALIDATION',"
                        + " metadata_hash, direct_metadata_hash, coverage_hash, 'r' || target_id, ?, request_id, target_id"
                        + " FROM temp_target_metadata WHERE request_id = ? AND target_id = ? RETURNING id", Long.class,
                        batch.id(), request, target);
                jdbc.update("INSERT INTO temp_analysis_evidence (request_id, temp_analysis_result_id, temp_evidence_id)"
                        + " VALUES (?, ?, ?)", request, result, evidence);
            }
        }
    }

    private void assertNoTemporaryData() {
        assertThat(data.count("analysis_request", "id = ?", request)).isZero();
        for (String table : List.of("request_target", "temp_target_metadata", "analysis_batch", "temp_analysis_result",
                "temp_evidence")) {
            assertThat(data.count(table, "request_id = ?", request)).as(table).isZero();
        }
        assertThat(data.count("target", "created_request_id = ?", request)).isZero();
    }

    @Override
    void onDrive(DriveAction action) throws Exception {
        super.onDrive(drive -> {
            start = drive;
            action.run(drive);
        });
    }

    @Override
    String absolute(String path) {
        return path.isEmpty() ? start.toString() : start.resolve(path).toString();
    }

    private String relative(String absolute) {
        return start.relativize(Path.of(absolute)).toString().replace('\\', '/');
    }

    private TargetSelection decision(String path) {
        return selected.decisions().get(target(path));
    }

    /** 확정 뒤에는 삭제된 대상도 있으므로 선별 직후의 경로를 사용한다. */
    private List<String> selectedPaths() {
        return selected.selected().stream().map(id -> relative(jdbc.queryForObject(
                "SELECT absolute_path FROM target WHERE id = ?", String.class, id))).toList();
    }

    private long confirmedSize(String path) {
        return jdbc.queryForObject("SELECT size_bytes FROM target_metadata WHERE target_id = ?", Long.class, target(path));
    }

    private String volumeOf(String path) {
        return jdbc.queryForObject("SELECT volume_id FROM target WHERE id = ?", String.class, target(path));
    }

    private static void report(String line) {
        System.out.println("REPORT " + line);
    }
}
