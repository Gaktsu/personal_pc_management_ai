package com.aiagent.application.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.aiagent.application.finalization.FinalizationInput;
import com.aiagent.application.finalization.RequestResultView;
import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.scan.ScanDecision;
import com.aiagent.core.scan.ScanPolicy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** 독립 검토에서 발견한 결함이 다시 생기지 않는지 확인한다. */
@EnabledOnOs(OS.WINDOWS)
class CollectionRegressionTest extends CollectionTestSupport {

    private static final Function<Path, ScanPolicy> GENERAL = start -> path -> ScanDecision.GENERAL;

    /** 경로 조회의 기준. 드라이브를 바꾸는 테스트에서는 드라이브 루트이다. */
    private Path base;

    @BeforeEach
    void reset() {
        clearConfirmedData();
        base = root;
    }

    @AfterEach
    void endOpenRequests() {
        jdbc.queryForList("SELECT id FROM analysis_request", Long.class).forEach(finalization::cancel);
    }

    @Override
    String absolute(String path) {
        return path.isEmpty() ? base.toString() : base.resolve(path).toString();
    }

    // ---- 장치 -----------------------------------------------------------------------------------------

    @Test
    void 다른_장치의_같은_경로로_확정_정보를_덮어쓰거나_판단을_재사용하지_않는다() throws Exception {
        write("disk1/shared/a.bin", 2000);
        write("disk2/shared/b.bin", 3000);
        write("disk2/shared/new/c.bin", 10);
        onDrive(drive -> {
            confirmOn(drive, "disk1");
            judge("shared");
            var before = confirmedData();
            attach(drive, "disk2");

            Map<Long, TargetSelection> decisions = scan(drive, 1000).decisions();
            assertThat(observation("shared").changeStatus()).isEqualTo(ChangeStatus.UNKNOWN);
            assertThat(decisions).containsEntry(target("shared"), TargetSelection.VOLUME_UNVERIFIED);
            assertThat(decisions.get(target("shared/new"))).isEqualTo(TargetSelection.VOLUME_UNVERIFIED);
            assertThat(analysisStatus("shared")).isEqualTo("NOT_ANALYZED");
            assertThat(complete().completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
            assertThat(confirmedData()).isEqualTo(before);

            attach(drive, "disk1");
            assertThat(scan(drive, 1000).decisions()).containsEntry(target("shared"), TargetSelection.REUSED);
        });
    }

    @Test
    void 메타데이터가_같은_복사본이어도_다른_장치이면_판단을_재사용하지_않는다() throws Exception {
        FileTime time = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
        for (String disk : List.of("disk1", "disk2")) {
            Files.setLastModifiedTime(write(disk + "/shared/a.bin", 2000), time);
            Files.setLastModifiedTime(root.resolve(disk + "/shared"), time);
        }
        onDrive(drive -> {
            confirmOn(drive, "disk1");
            judge("shared");
            var before = confirmedData();
            attach(drive, "disk2");

            assertThat(scan(drive, 1000).decisions()).containsEntry(target("shared"), TargetSelection.VOLUME_UNVERIFIED);
            complete();
            assertThat(confirmedData()).isEqualTo(before);
        });
    }

    @Test
    void 장치를_모르는_기존_대상에_새_장치를_연결하지_않는다() {
        write("app/a.bin", 2000);
        confirmCurrentState();
        judge("app");
        jdbc.update("UPDATE target SET volume_id = NULL WHERE id = ?", target("app"));
        var before = confirmedData().get("target_metadata").stream()
                .filter(row -> ((Number) row.get("target_id")).longValue() == target("app")).toList();
        write("app/a.bin", 2500);
        write("added/b.bin", 10);

        assertThat(scan(root, 0).decisions()).containsEntry(target("app"), TargetSelection.VOLUME_UNVERIFIED);
        complete();

        assertThat(jdbc.queryForObject("SELECT volume_id FROM target WHERE id = ?", String.class, target("app"))).isNull();
        assertThat(confirmedData().get("target_metadata")).containsAll(before);
        assertThat(validity("app")).isEqualTo("VALID");
        assertThat(jdbc.queryForObject("SELECT volume_id FROM target WHERE id = ?", String.class, target("added")))
                .as("같은 장치에서 새로 발견한 대상은 확정한다").isNotNull();
    }

    @Test
    void 탐색_중_장치가_바뀌면_이름이_같은_기존_대상과_신규_대상을_모두_확정하지_않는다() throws Exception {
        write("disk1/a/x.bin", 2000);
        write("disk1/b/x.bin", 2000);
        write("disk2/a/x.bin", 5000);
        write("disk2/b/x.bin", 7000);
        write("disk2/b/new/y.bin", 100);
        onDrive(drive -> {
            confirmOn(drive, "disk1");
            judge("a");
            judge("b");
            var before = confirmedData();
            boolean[] swapped = new boolean[1];

            collectWith(drive, 0, start -> path -> {
                if (path.endsWith("b") && !swapped[0]) {
                    swapped[0] = true;
                    attach(drive, "disk2");
                }
                return ScanDecision.GENERAL;
            });
            SelectionResult result = select();

            assertThat(swapped[0]).isTrue();
            assertThat(isRegistered("b/new")).as("바뀐 장치의 폴더까지 탐색한 상황").isTrue();
            assertThat(result.selected()).isEmpty();
            assertThat(result.decisions().values()).containsOnly(TargetSelection.VOLUME_UNVERIFIED);
            assertThat(complete().completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
            assertThat(confirmedData()).isEqualTo(before);
            assertThat(isRegistered("b/new")).isFalse();
        });
    }

    // ---- 그룹 -----------------------------------------------------------------------------------------

    @Test
    void 좁은_범위에서_근거가_바뀌면_범위_밖의_그룹_구성원도_다음에_재분석한다() {
        for (String name : List.of("x/source", "x/direct", "y/group", "y/shared", "y/far")) {
            write(name + "/a.bin", 2000);
        }
        confirmCurrentState();
        judge("x/direct", data.confirmedEvidence(target("x/source")));
        List.of("y/group", "y/shared", "y/far").forEach(name -> judge(name));
        long program = data.confirmedProgram();
        long other = data.confirmedProgram();
        List.of("x/direct", "y/group", "y/shared").forEach(name -> member(program, name, "VALID"));
        List.of("y/shared", "y/far").forEach(name -> member(other, name, "VALID"));
        write("x/source/a.bin", 2001);

        scan(root.resolve("x"), 1000);
        complete();

        assertThat(validity("y/group")).isEqualTo("NEEDS_REVIEW");
        assertThat(validity("y/shared")).isEqualTo("NEEDS_REVIEW");
        assertThat(validity("y/far")).as("공용 구성원의 다른 그룹으로는 확장하지 않는다").isEqualTo("VALID");
        assertThat(scan(root, 1000).decisions()).containsEntry(target("x/direct"), TargetSelection.REANALYZE)
                .containsEntry(target("y/group"), TargetSelection.REANALYZE)
                .containsEntry(target("y/shared"), TargetSelection.REANALYZE)
                .containsEntry(target("y/far"), TargetSelection.REUSED);
    }

    @Test
    void 재분석을_마치지_못하고_끝난_그룹은_다음_요청에서도_재분석한다() {
        for (String name : List.of("source", "direct", "group")) {
            write(name + "/a.bin", 2000);
        }
        confirmCurrentState();
        judge("direct", data.confirmedEvidence(target("source")));
        judge("group");
        long program = data.confirmedProgram();
        member(program, "direct", "VALID");
        member(program, "group", "VALID");
        write("source/a.bin", 2001);
        scan(root, 1000);
        // 한도에 도달해 배정한 대상을 하나도 분석하지 못하고 끝난 상황
        assertThat(complete().completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);

        assertThat(scan(root, 1000).decisions()).containsEntry(target("direct"), TargetSelection.REANALYZE)
                .containsEntry(target("group"), TargetSelection.REANALYZE);
    }

    @Test
    void 재검토가_필요한_구성원이_있는_그룹의_판단은_재사용하지_않는다() {
        for (String name : List.of("x/a", "y/b", "x/c")) {
            write(name + "/a.bin", 2000);
        }
        confirmCurrentState();
        List.of("x/a", "y/b", "x/c").forEach(name -> judge(name));
        long program = data.confirmedProgram();
        member(program, "x/a", "VALID");
        member(program, "y/b", "NEEDS_REVIEW");

        assertThat(scan(root.resolve("x"), 1000).decisions()).containsEntry(target("x/a"), TargetSelection.REANALYZE)
                .containsEntry(target("x/c"), TargetSelection.REUSED);
    }

    // ---- 보호 정책 --------------------------------------------------------------------------------------

    @Test
    void 보호_항목을_포함한_폴더는_통째로_선별하지_않고_안전한_하위만_선별한다() {
        // NTUSER.DAT은 실제 보호 규칙에서 위치와 관계없이 보호 대상이다.
        write("backup/profile/NTUSER.DAT", 5000);
        write("backup/profile/cache/a.bin", 2000);
        write("backup/files/b.bin", 3000);

        SelectionResult result = scan(root, 1000);

        assertThat(result.selected()).containsExactly(target("backup/files"), target("backup/profile/cache"));
        assertThat(result.decisions()).containsEntry(target("backup"), TargetSelection.CONTAINS_GUARDED)
                .containsEntry(target("backup/profile"), TargetSelection.CONTAINS_GUARDED);
        assertThat(observation("backup").sizeBytes()).as("전체 용량").isEqualTo(10_000);
        assertThat(observation("backup").protectedBytes()).isEqualTo(5000);
        assertThat(observation("backup").candidateBytes()).isEqualTo(5000);
    }

    @Test
    void 보호_여부를_모르는_항목을_포함한_폴더도_통째로_선별하지_않는다() {
        write("Microsoft/Vault/v.bin", 100);
        write("Microsoft/other/o.bin", 2000);
        collectWith(root, 1000, start -> path -> path.endsWith("Vault") || path.getParent().endsWith("Vault")
                ? ScanDecision.UNKNOWN : ScanDecision.GENERAL);

        SelectionResult result = select();

        assertThat(result.selected()).containsExactly(target("Microsoft/other"));
        assertThat(result.decisions()).containsEntry(target("Microsoft"), TargetSelection.CONTAINS_GUARDED);
    }

    @Test
    void 기존_정리_후보에_보호_항목이_생기면_후보_판단을_유지하지_않는다() {
        write("app/a.bin", 2000);
        confirmCurrentState();
        judge("app");
        jdbc.update("UPDATE analysis_result SET decision_status = 'CANDIDATE' WHERE target_id = ?", target("app"));

        collectWith(root, 1000, start -> path -> path.endsWith("a.bin") ? ScanDecision.PROTECTED : ScanDecision.GENERAL);
        select();
        complete();

        assertThat(validity("app")).isEqualTo("NEEDS_REVIEW");
    }

    @Test
    void 보호_파일의_용량은_최소_용량과_분석_순서에_반영하지_않는다() {
        write("pagefile.sys", 9000);
        write("app/a.bin", 2000);
        write("mostly/protected.dat", 9000);
        write("mostly/b.bin", 500);
        write("small.txt", 5);
        collectWith(root, 1000, start -> path -> path.endsWith("pagefile.sys") || path.endsWith("protected.dat")
                ? ScanDecision.PROTECTED : ScanDecision.GENERAL);

        SelectionResult result = select();

        assertThat(result.selected()).containsExactly(target("app"));
        assertThat(result.decisions()).containsEntry(target("mostly"), TargetSelection.BELOW_MINIMUM);
        assertThat(observation("").sizeBytes()).isEqualTo(20_505);
        assertThat(observation("").protectedBytes()).isEqualTo(18_000);
    }

    // ---- 요청 처리 --------------------------------------------------------------------------------------

    @Test
    void 탐색하지_않은_요청은_선별하거나_정상_완료할_수_없다() {
        request = collection.createRequest(root, 0, "{}");

        assertThatThrownBy(this::select).isInstanceOf(RequestAccessException.class);
        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.FAILED);
        assertThat(view.message()).isEqualTo("초기 탐색을 실행하지 않았습니다.");
        assertThat(data.count("analysis_request", "id = ?", request)).isZero();
    }

    @Test
    void 예외로_중단된_탐색은_일부가_저장되어도_확정하지_않는다() {
        for (int i = 0; i < 700; i++) {
            write("d" + i + "/a.bin", 1);
        }
        var before = confirmedData();

        assertThatThrownBy(() -> collectWith(start -> path -> {
            if (path.endsWith("d99")) {
                throw new IllegalStateException("탐색 오류");
            }
            return ScanDecision.GENERAL;
        })).hasMessage("탐색 오류");

        assertThat(data.count("temp_target_metadata", "request_id = ?", request)).isPositive();
        assertThat(requests.findById(request).orElseThrow().collectionStatus()).isEqualTo(CollectionStatus.FAILED);
        assertThatThrownBy(this::select).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> collection.collect(request)).isInstanceOf(RequestAccessException.class);
        assertThat(complete().completion()).isEqualTo(Completion.FAILED);
        assertThat(confirmedData()).isEqualTo(before);
        assertThat(data.count("target", "registration_status = 'PROVISIONAL'")).isZero();
    }

    @Test
    void 비정상_종료로_탐색_중_상태에_남은_요청은_확정하지_않는다() {
        request = collection.createRequest(root, 0, "{}");
        control.startCollection(request);

        assertThat(finalization.complete(request, FinalizationInput.NONE).completion()).isEqualTo(Completion.FAILED);
    }

    @Test
    void 일부를_조회하지_못해도_끝까지_탐색했으면_완료된_탐색이다() throws IOException {
        write("denied/a.bin", 10);
        write("ok/b.bin", 10);

        withListingDenied(root.resolve("denied"), () -> collect(0));

        assertThat(requests.findById(request).orElseThrow().collectionStatus()).isEqualTo(CollectionStatus.COMPLETED);
        select();
        assertThat(complete().completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(isRegistered("ok")).isTrue();
    }

    @Test
    void 지문을_만들지_못한_관찰값으로_확정된_지문을_덮어쓰지_않는다() {
        write("app/a.bin", 2000);
        write("system/s.bin", 100);
        Function<Path, ScanPolicy> policy = start -> path -> path.startsWith(root.resolve("system"))
                ? ScanDecision.PROTECTED : ScanDecision.GENERAL;
        collectWith(policy);
        select();
        complete();
        judge("app");
        var before = confirmedData();
        collectWith(policy);
        // 지문 보관 한도를 넘은 일반 폴더와, 이번에는 조회하지 못한 보호 폴더의 관찰값
        jdbc.update("UPDATE temp_target_metadata SET metadata_hash = NULL, direct_metadata_hash = NULL, coverage_hash = NULL,"
                + " change_status = 'UNKNOWN' WHERE request_id = ?", request);
        jdbc.update("UPDATE temp_target_metadata SET size_bytes = NULL, protected_bytes = 0,"
                + " coverage_status = 'PROTECTED_EXCLUDED' WHERE target_id = ?", target("system"));

        select();
        complete();

        assertThat(confirmedData()).isEqualTo(before);
    }

    @Test
    void 누락_대상을_확인하는_동안에도_취소할_수_있다() throws IOException {
        for (int i = 0; i < 300; i++) {
            Files.createDirectory(root.resolve("d" + i));
        }
        confirmCurrentState();
        for (int i = 0; i < 300; i++) {
            Files.delete(root.resolve("d" + i));
        }
        var before = confirmedData();
        int[] checked = new int[1];

        CollectionResult result = collectWith(start -> path -> {
            if (!path.equals(root) && ++checked[0] == 10) {
                control.requestCancel(request, Instant.now());
                pause();
            }
            return ScanDecision.GENERAL;
        });

        assertThat(result.cancelled()).isTrue();
        assertThat(checked[0]).isLessThan(20);
        finalization.cancel(request);
        assertThat(confirmedData()).isEqualTo(before);
    }

    // ---- 대소문자 ---------------------------------------------------------------------------------------

    @Test
    void 시작_경로나_그_상위의_대소문자만_바뀌면_이전_이름의_대상을_남기지_않는다() {
        write("Data/Sub/deep/a.bin", 10);
        base = root.resolve("Data/Sub");
        scan(base, 0);
        complete();
        rename("Data", "data");
        assertRenamed("Data/Sub", "data/Sub");
        rename("data/Sub", "data/sub");
        assertRenamed("data/Sub", "data/sub");
    }

    private void assertRenamed(String before, String after) {
        base = root.resolve(after);
        scan(base, 0);
        complete();
        base = root;
        assertThat(isRegistered(before)).isFalse();
        assertThat(isRegistered(before + "/deep")).isFalse();
        assertThat(isRegistered(after)).isTrue();
        assertThat(isRegistered(after + "/deep")).isTrue();
    }

    @Test
    void 대소문자를_구분하는_폴더의_이름이_비슷한_두_디렉토리를_따로_처리한다() throws Exception {
        Path folder = Files.createDirectory(root.resolve("cs"));
        assumeTrue(new ProcessBuilder("fsutil", "file", "setCaseSensitiveInfo", folder.toString(), "enable")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0, "대소문자 구분을 설정할 수 없는 환경");
        write("cs/Data/Sub/a.bin", 2000);
        write("cs/data/Sub/b.bin", 3000);
        scan(folder.resolve("Data"), 0);
        complete();

        scan(folder.resolve("data"), 0);
        complete();
        assertThat(isRegistered("cs/Data")).as("시작 경로와 이름이 비슷한 다른 디렉토리").isTrue();
        assertThat(isRegistered("cs/Data/Sub")).isTrue();

        SelectionResult result = scan(folder, 1000);
        assertThat(result.selected()).containsExactly(target("cs/data"), target("cs/Data"));
        complete();
        deleteTree(folder.resolve("Data"));
        scan(folder, 0);
        complete();
        assertThat(isRegistered("cs/Data")).isFalse();
        assertThat(isRegistered("cs/data/Sub")).isTrue();
    }

    // ---- 공통 -----------------------------------------------------------------------------------------

    private SelectionResult scan(Path start, long minSizeBytes) {
        collect(start, minSizeBytes);
        return select();
    }

    private void confirmOn(Path drive, String folder) {
        attach(drive, folder);
        base = drive;
        collectWith(drive, 0, GENERAL);
        select();
        complete();
    }

    private void member(long program, String path, String validity) {
        jdbc.update("INSERT INTO program_target VALUES (?, ?, 'r', ?)", program, target(path), validity);
        jdbc.update("INSERT INTO program_target_evidence VALUES (?, ?, ?)", program, target(path),
                data.confirmedEvidence(target(path)));
    }

    private void rename(String from, String to) {
        // Files.move는 대소문자만 다른 이름을 같은 파일로 보고 아무것도 하지 않는다.
        assertThat(root.resolve(from).toFile().renameTo(root.resolve(to).toFile())).isTrue();
    }
}
