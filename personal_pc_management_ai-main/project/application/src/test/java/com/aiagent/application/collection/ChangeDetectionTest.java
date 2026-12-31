package com.aiagent.application.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.RequestStatus;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.scan.SafetyScanPolicy;
import com.aiagent.core.scan.ScanDecision;
import com.aiagent.core.scan.ScanIssue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** 탐색 결과의 임시 기록과 변경 감지 */
@EnabledOnOs(OS.WINDOWS)
class ChangeDetectionTest extends CollectionTestSupport {

    @Test
    void 새로_발견한_디렉토리를_임시로만_기록한다() {
        write("app/cache/a.bin", 30);
        write("app/b.bin", 5);
        var before = confirmedData();

        CollectionResult result = collect(0);

        assertThat(result.cancelled()).isFalse();
        assertThat(result.fileCount()).isEqualTo(2);
        TargetObservation app = observation("app");
        assertThat(app.changeStatus()).isEqualTo(ChangeStatus.NEW_OBSERVATION);
        assertThat(app.sizeBytes()).isEqualTo(35);
        assertThat(app.metadataHash()).isNotNull();
        assertThat(isRegistered("app/b.bin")).as("분석에 필요하지 않은 파일은 저장하지 않는다").isFalse();
        assertThat(jdbc.queryForList("SELECT parent_id FROM target WHERE id IN (?, ?) ORDER BY absolute_path", Long.class,
                target("app"), target("app/cache"))).containsExactly(target(""), target("app"));
        assertThat(confirmedData()).isEqualTo(before);
    }

    @Test
    void 변경된_대상과_그_상위만_변경으로_구분한다() {
        write("same/a.bin", 10);
        write("changed/deep/b.bin", 10);
        confirmCurrentState();
        write("changed/deep/b.bin", 11);
        write("added/c.bin", 1);

        collect(0);

        assertThat(observation("same").changeStatus()).isEqualTo(ChangeStatus.UNCHANGED);
        assertThat(observation("changed/deep").changeStatus()).isEqualTo(ChangeStatus.CHANGED);
        assertThat(observation("changed").changeStatus()).isEqualTo(ChangeStatus.CHANGED);
        assertThat(observation("").changeStatus()).isEqualTo(ChangeStatus.CHANGED);
        assertThat(observation("added").changeStatus()).isEqualTo(ChangeStatus.NEW_OBSERVATION);
    }

    @Test
    void 삭제된_디렉토리는_최상위만_삭제로_기록하고_확정하면_하위까지_제거된다() throws IOException {
        write("gone/sub/a.bin", 10);
        write("kept/b.bin", 10);
        confirmCurrentState();
        long gone = target("gone");
        long sub = target("gone/sub");
        deleteTree(root.resolve("gone"));

        collect(0);

        TargetObservation deleted = observations.findTarget(request, gone).orElseThrow();
        assertThat(deleted.changeStatus()).isEqualTo(ChangeStatus.DELETED_CONFIRMED);
        assertThat(deleted.sizeBytes()).isNull();
        assertThat(observations.findTarget(request, sub)).isEmpty();
        assertThat(select().decisions()).containsEntry(gone, TargetSelection.DELETED);
        assertThat(isRegistered("gone")).as("확정 전에는 기존 정보를 유지한다").isTrue();
        complete();
        assertThat(isRegistered("gone")).isFalse();
        assertThat(isRegistered("gone/sub")).isFalse();
        assertThat(isRegistered("kept")).isTrue();
    }

    @Test
    void 접근_실패와_그_하위는_삭제가_아니라_미확인으로_기록하고_기존_정보를_유지한다() throws IOException {
        write("denied/sub/a.bin", 10);
        write("other/b.bin", 10);
        confirmCurrentState();
        Map<String, Object> before = metadata("denied");

        withListingDenied(root.resolve("denied"), () -> collect(0));

        TargetObservation denied = observation("denied");
        assertThat(denied.scanStatus()).isEqualTo(ScanStatus.FAILED);
        assertThat(denied.changeStatus()).isEqualTo(ChangeStatus.UNKNOWN);
        assertThat(observation("denied/sub").scanStatus()).isEqualTo(ScanStatus.NOT_SCANNED);
        assertThat(observation("denied/sub").changeStatus()).isEqualTo(ChangeStatus.UNKNOWN);
        assertThat(observation("").coverageStatus()).isEqualTo(CoverageStatus.UNEXPECTED_MISSING);
        assertThat(observation("other").changeStatus()).isEqualTo(ChangeStatus.UNCHANGED);
        assertThat(select().decisions()).containsEntry(target("denied"), TargetSelection.NOT_OBSERVED);
        assertThat(analysisStatus("denied")).isEqualTo("NOT_ANALYZED");
        complete();
        assertThat(metadata("denied")).isEqualTo(before);
        assertThat(isRegistered("denied/sub")).isTrue();
    }

    @Test
    void 시작_경로가_없어도_삭제로_확정하지_않는다() throws IOException {
        write("app/a.bin", 10);
        confirmCurrentState();
        long app = target("app");
        Map<String, Object> before = metadata("app");
        deleteTree(root);

        CollectionResult result = collect(0);

        assertThat(result.rootIssue()).isEqualTo(ScanIssue.NOT_FOUND);
        assertThat(observation("").changeStatus()).isEqualTo(ChangeStatus.UNKNOWN);
        assertThat(observation("").scanStatus()).isEqualTo(ScanStatus.FAILED);
        assertThat(select().selected()).isEmpty();
        complete();
        assertThat(target("app")).isEqualTo(app);
        assertThat(metadata("app")).isEqualTo(before);
    }

    @Test
    void 처음_지정한_경로가_없으면_아무_대상도_등록하지_않는다() {
        CollectionResult result = collect(root.resolve("none"), 0);

        assertThat(result.rootIssue()).isEqualTo(ScanIssue.NOT_FOUND);
        assertThat(data.count("request_target", "request_id = ?", request)).isZero();
    }

    @Test
    void 디렉토리가_파일이나_링크로_바뀌면_기존_대상은_삭제로_기록한다() throws Exception {
        write("toFile/a.bin", 10);
        write("toLink/b.bin", 10);
        write("kept/c.bin", 10);
        confirmCurrentState();
        long toFile = target("toFile");
        long toLink = target("toLink");
        deleteTree(root.resolve("toFile"));
        write("toFile", 3);
        deleteTree(root.resolve("toLink"));
        run("mklink", "/J", absolute("toLink"), absolute("kept"));

        collect(0);

        for (long id : List.of(toFile, toLink)) {
            assertThat(observations.findTarget(request, id).orElseThrow().changeStatus())
                    .isEqualTo(ChangeStatus.DELETED_CONFIRMED);
        }
        Files.delete(root.resolve("toLink"));
    }

    @Test
    void 이름의_대소문자가_바뀌면_기존_대상의_삭제와_새_대상으로_처리한다() throws IOException {
        write("Name/a.bin", 10);
        confirmCurrentState();
        long old = target("Name");
        // Files.move는 대소문자만 다른 이름을 같은 파일로 보고 아무것도 하지 않는다.
        assertThat(root.resolve("Name").toFile().renameTo(root.resolve("name").toFile())).isTrue();

        collect(0);
        select();
        complete();

        assertThat(isRegistered("Name")).isFalse();
        assertThat(target("name")).isNotEqualTo(old);
    }

    @Test
    void 같은_드라이브_문자에_다른_장치가_연결되면_삭제로_확정하지_않는다() throws Exception {
        write("disk1/photos/a.bin", 10);
        write("disk2/music/b.bin", 10);
        onDrive(drive -> {
            attach(drive, "disk1");
            collect(drive, 0);
            select();
            complete();
            attach(drive, "disk2");

            collect(drive, 0);

            assertThat(jdbc.queryForObject("SELECT m.change_status FROM temp_target_metadata m"
                    + " JOIN target t ON t.id = m.target_id WHERE m.request_id = ? AND t.absolute_path = ?", String.class,
                    request, drive.resolve("photos").toString())).isEqualTo("UNKNOWN");
        });
        finalization.cancel(request);
    }

    @Test
    void 관찰_범위가_달라지면_변경_여부를_단정하지_않는다() {
        write("app/data/a.bin", 10);
        confirmCurrentState();

        collectWith(path -> p -> p.endsWith("data") ? ScanDecision.PROTECTED_EXCLUDE : ScanDecision.GENERAL);

        assertThat(observation("app").scanStatus()).isEqualTo(ScanStatus.SUCCESS);
        assertThat(observation("app").coverageStatus()).isEqualTo(CoverageStatus.PROTECTED_EXCLUDED);
        assertThat(observation("app").changeStatus()).isEqualTo(ChangeStatus.UNKNOWN);
    }

    @Test
    void 탐색_중_링크로_바뀐_폴더에서_읽은_정보는_남기지_않는다() throws IOException {
        // 새 폴더(inner)를 먼저 기록한 뒤, 같은 상위의 다음 항목(z.bin)을 읽기 직전에 상위를 접합점으로 바꾼다.
        write("app/inner/a.bin", 10);
        write("app/z.bin", 10);
        Path outside = Files.createDirectory(root.resolveSibling(root.getFileName() + "-outside"));
        Files.write(outside.resolve("z.bin"), new byte[5000]);

        collectWith(start -> {
            var policy = SafetyScanPolicy.forStoredRoot(start);
            return path -> {
                if (path.endsWith("z.bin") && Files.notExists(root.resolve("moved"))) {
                    swap(root.resolve("app"), root.resolve("moved"), outside);
                }
                return policy.inspect(path);
            };
        });

        assertThat(isRegistered("app/inner")).isFalse();
        assertThat(observation("app").sizeBytes()).isNull();
        assertThat(observation("app").scanStatus()).isEqualTo(ScanStatus.PARTIAL_SUCCESS);
        assertThat(data.count("temp_target_metadata", "request_id = ? AND size_bytes >= 5000", request)).isZero();
        Files.delete(root.resolve("app"));
    }

    @Test
    void 요청을_만든_뒤_시작_경로가_링크로_바뀌면_탐색하지_않는다() throws Exception {
        write("start/a.bin", 10);
        Path start = root.resolve("start");
        request = collection.createRequest(start, 0, "{}");
        write("outside/b.bin", 10);
        swap(start, root.resolve("moved"), root.resolve("outside"));

        CollectionResult result = collection.collect(request);

        assertThat(result.rootIssue()).isEqualTo(ScanIssue.OUT_OF_SCOPE);
        assertThat(data.count("request_target", "request_id = ?", request)).isZero();
        Files.delete(start);
    }

    @Test
    void 탐색_중_취소하면_더_기록하지_않고_기존_확정_정보를_보존한다() {
        for (int i = 0; i < 20; i++) {
            write("d" + i + "/a.bin", 10);
        }
        confirmCurrentState();
        write("d0/a.bin", 99);
        var before = confirmedData();

        CollectionResult result = collectWith(start -> path -> {
            if (path.endsWith("d5")) {
                control.requestCancel(request, Instant.now());
                pause();
            }
            return ScanDecision.GENERAL;
        });

        assertThat(result.cancelled()).isTrue();
        assertThat(data.count("temp_target_metadata", "request_id = ?", request)).isZero();
        assertThat(select().cancelled()).isTrue();
        finalization.cancel(request);
        assertThat(confirmedData()).isEqualTo(before);
        assertThat(data.count("analysis_request", "id = ?", request)).isZero();
        assertThat(data.count("target", "registration_status = 'PROVISIONAL' AND created_request_id = ?", request)).isZero();
    }

    @Test
    void 이전에_확정한_파일은_변경_여부를_기록한다() {
        write("app/a.bin", 10);
        confirmCurrentState();
        jdbc.update("INSERT INTO target (name, type, registration_status, absolute_path, volume_id)"
                + " SELECT 'a.bin', 'FILE', 'CONFIRMED', ?, volume_id FROM target WHERE id = ?", absolute("app/a.bin"), target("app"));

        collect(0);

        assertThat(observation("app/a.bin").sizeBytes()).isEqualTo(10);
        assertThat(observation("app/a.bin").changeStatus()).isEqualTo(ChangeStatus.NEW_OBSERVATION);
    }

    @Test
    void 탐색을_마친_요청은_다시_탐색하거나_선별할_수_없다() {
        write("app/a.bin", 10);
        collect(0);
        select();

        assertThat(requests.findById(request).orElseThrow().status()).isEqualTo(RequestStatus.ANALYZING);
        assertThatThrownBy(() -> collection.collect(request)).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(this::select).isInstanceOf(RequestAccessException.class);
    }

    private Map<String, Object> metadata(String path) {
        return jdbc.queryForMap("SELECT * FROM target_metadata WHERE target_id = ?", target(path));
    }

    private static void swap(Path directory, Path moved, Path linkTarget) {
        try {
            Files.move(directory, moved);
            run("mklink", "/J", directory.toString(), linkTarget.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
