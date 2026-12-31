package com.aiagent.application.collection;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aiagent.application.finalization.PreviousJudgementReviewer.Review;
import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.repository.RequestSnapshot;
import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.RegistrationStatus;
import com.aiagent.core.model.RequestStatus;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TargetType;
import com.aiagent.core.scan.ScanDecision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** 분석 대상 선별과 기존 판단의 재사용 */
@EnabledOnOs(OS.WINDOWS)
class TargetSelectionTest extends CollectionTestSupport {

    @Test
    void 최소_용량_이상인_최상위_디렉토리를_용량이_큰_순서로_묶음에_배정한다() {
        write("small/a.bin", 99);
        write("medium/b.bin", 100);
        write("large/sub/c.bin", 300);
        write("middle/d.bin", 200);
        collect(100);

        SelectionResult result = selection.select(request, 2);

        assertThat(result.selected()).containsExactly(target("large"), target("middle"), target("medium"));
        assertThat(result.decisions())
                .containsEntry(target(""), TargetSelection.CONTAINER)
                .containsEntry(target("large/sub"), TargetSelection.COVERED_BY_PARENT)
                .containsEntry(target("small"), TargetSelection.BELOW_MINIMUM);
        List<List<Long>> assigned = batches.findAll(request).stream().map(AnalysisBatch::id)
                .map(id -> batches.findTargetIds(request, id)).toList();
        assertThat(assigned).containsExactly(List.of(target("large"), target("middle")), List.of(target("medium")));
        assertThat(analysisStatus("small")).isEqualTo("PENDING");
    }

    @Test
    void 시작_경로에_직접_있는_파일이_크면_시작_경로도_분석한다() {
        write("big.bin", 500);
        write("app/a.bin", 200);
        collect(100);

        assertThat(select().selected()).containsExactly(target(""), target("app"));
    }

    @Test
    void 변경이_없고_근거가_유효한_판단은_재사용한다() {
        write("app/sub/a.bin", 100);
        write("other/b.bin", 100);
        confirmCurrentState();
        judge("app");
        judge("other");
        collect(0);

        SelectionResult result = select();

        assertThat(result.selected()).isEmpty();
        assertThat(result.decisions()).containsEntry(target("app"), TargetSelection.REUSED)
                .containsEntry(target("app/sub"), TargetSelection.COVERED_BY_PARENT);
        assertThat(complete().completion()).isEqualTo(Completion.COMPLETED);
        assertThat(validity("app")).isEqualTo("VALID");
    }

    @Test
    void 변경되었거나_유효하지_않은_기존_판단은_다시_분석한다() {
        write("changed/a.bin", 100);
        write("invalid/b.bin", 100);
        write("unverified/c.bin", 100);
        confirmCurrentState();
        judge("changed");
        judge("invalid");
        judge("unverified", data.confirmedEvidence(null));
        jdbc.update("UPDATE analysis_result SET validity_status = 'NEEDS_REVIEW' WHERE target_id = ?", target("invalid"));
        write("changed/a.bin", 101);
        collect(0);

        SelectionResult result = select();

        assertThat(result.decisions()).containsEntry(target("changed"), TargetSelection.REANALYZE)
                .containsEntry(target("invalid"), TargetSelection.REANALYZE)
                .containsEntry(target("unverified"), TargetSelection.REANALYZE);
    }

    @Test
    void 근거의_출처가_바뀌면_의존하는_대상과_같은_그룹까지만_다시_분석한다() {
        for (String name : List.of("source", "direct", "group", "shared", "far")) {
            write(name + "/a.bin", 100);
        }
        confirmCurrentState();
        long evidence = data.confirmedEvidence(target("source"));
        judge("direct", evidence);
        judge("group");
        judge("shared");
        judge("far");
        long program = data.confirmedProgram();
        long otherProgram = data.confirmedProgram();
        member(program, "direct");
        member(program, "group");
        member(program, "shared");
        member(otherProgram, "shared");
        member(otherProgram, "far");
        write("source/a.bin", 101);
        collect(0);

        Map<Long, TargetSelection> decisions = select().decisions();

        assertThat(observation("direct").changeStatus()).isEqualTo(ChangeStatus.UNCHANGED);
        assertThat(decisions).containsEntry(target("direct"), TargetSelection.REANALYZE)
                .containsEntry(target("group"), TargetSelection.REANALYZE)
                .containsEntry(target("shared"), TargetSelection.REANALYZE)
                .containsEntry(target("far"), TargetSelection.REUSED);
    }

    @Test
    void 그룹_구성원이_삭제되면_남은_구성원을_다시_분석한다() throws Exception {
        write("gone/a.bin", 100);
        write("member/b.bin", 100);
        confirmCurrentState();
        judge("member");
        long program = data.confirmedProgram();
        member(program, "gone");
        member(program, "member");
        deleteTree(root.resolve("gone"));
        collect(0);

        assertThat(select().decisions()).containsEntry(target("member"), TargetSelection.REANALYZE);
    }

    @Test
    void 최소_용량_미만으로_줄어든_대상은_제외하되_기존_판단을_보존한다() {
        write("app/a.bin", 200);
        confirmCurrentState();
        judge("app");
        write("app/a.bin", 50);
        collect(100);

        assertThat(select().decisions()).containsEntry(target("app"), TargetSelection.BELOW_MINIMUM);
        assertThat(analysisStatus("app")).isEqualTo("PENDING");
        assertThat(complete().completion()).isEqualTo(Completion.COMPLETED);
        assertThat(validity("app")).isEqualTo("NEEDS_REVIEW");
        assertThat(jdbc.queryForObject("SELECT purpose FROM analysis_result WHERE target_id = ?", String.class, target("app")))
                .isEqualTo("old");
        assertThat(jdbc.queryForObject("SELECT size_bytes FROM target_metadata WHERE target_id = ?", Long.class, target("app")))
                .isEqualTo(50);
    }

    @Test
    void 시스템_보호_대상은_용량이_커도_분석하지_않고_정상_제외한다() {
        write("system/sub/a.bin", 1000);
        write("app/b.bin", 100);
        collectWith(start -> path -> path.startsWith(root.resolve("system")) ? ScanDecision.PROTECTED : ScanDecision.GENERAL);

        SelectionResult result = select();

        assertThat(result.selected()).containsExactly(target("app"));
        assertThat(result.decisions()).containsEntry(target("system"), TargetSelection.PROTECTED)
                .containsEntry(target("system/sub"), TargetSelection.PROTECTED);
        assertThat(observation("system").sizeBytes()).isEqualTo(1000);
        assertThat(analysisStatus("system")).isEqualTo("PENDING");
    }

    @Test
    void 일부를_조회하지_못한_디렉토리는_미분석으로_두고_완전한_하위를_분석한다() throws Exception {
        write("app/denied/a.bin", 100);
        write("app/ok/b.bin", 100);
        withListingDenied(root.resolve("app/denied"), () -> collect(50));

        SelectionResult result = select();

        assertThat(result.selected()).containsExactly(target("app/ok"));
        assertThat(result.decisions()).containsEntry(target("app"), TargetSelection.NOT_OBSERVED);
        assertThat(analysisStatus("app")).isEqualTo("NOT_ANALYZED");
        assertThat(complete().completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
    }

    @Test
    void 여러_프로그램의_데이터를_담는_폴더는_하위에서_대상을_고른다() {
        Map<String, ProtectionStatus> paths = new HashMap<>();
        for (String path : List.of("C:\\", "C:\\Users", "C:\\Users\\me", "C:\\Program Files", "C:\\Windows.old",
                "C:\\Windows.old\\x")) {
            paths.put(path, ProtectionStatus.UNKNOWN);
        }
        for (String path : List.of("C:\\Users\\me\\AppData", "C:\\Users\\me\\AppData\\Local",
                "C:\\Users\\me\\AppData\\Local\\App", "C:\\Users\\me\\AppData\\Local\\App\\Cache",
                "C:\\Program Files\\Tool")) {
            paths.put(path, ProtectionStatus.GENERAL);
        }
        paths.put("C:\\Windows", ProtectionStatus.PROTECTED);

        assertThat(selectedPaths(paths)).containsExactlyInAnyOrder("C:\\Users\\me\\AppData\\Local\\App",
                "C:\\Program Files\\Tool", "C:\\Windows.old");
    }

    /** 모든 용량이 가장 깊은 디렉토리에 있는 구조에서 고른 경로 */
    private static List<String> selectedPaths(Map<String, ProtectionStatus> paths) {
        Map<Long, Target> targets = new HashMap<>();
        Map<Long, TargetObservation> observed = new HashMap<>();
        List<String> ordered = new ArrayList<>(paths.keySet());
        for (int i = 0; i < ordered.size(); i++) {
            String path = ordered.get(i);
            String prefix = path.endsWith("\\") ? path : path + "\\";
            long size = 1000 * ordered.stream().filter(p -> p.equals(path) || p.startsWith(prefix))
                    .filter(p -> ordered.stream().noneMatch(q -> q.startsWith(p.endsWith("\\") ? p : p + "\\") && !q.equals(p)))
                    .count();
            boolean guarded = ordered.stream().anyMatch(p -> !p.equals(path) && p.startsWith(prefix)
                    && paths.get(p) != ProtectionStatus.GENERAL);
            targets.put((long) i, new Target((long) i, null, path, TargetType.DIRECTORY, RegistrationStatus.CONFIRMED, null, path,
                    "v"));
            observed.put((long) i, new TargetObservation(1, i, null, paths.get(path), null, CoverageStatus.COMPLETE, 0, "c", "m",
                    size, "d", ScanStatus.SUCCESS, ChangeStatus.NEW_OBSERVATION, 0, guarded, "v"));
        }
        AnalysisRequest request = new AnalysisRequest(1L, "C:\\", 100, RequestStatus.COLLECTING, null, "{}", 0, 0, null, null,
                CollectionStatus.COMPLETED);
        RequestSnapshot snapshot = new RequestSnapshot(request, targets, Map.of(), observed, Set.of(), Map.of(), List.of(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, List.of(),
                List.of(), Map.of(), Map.of(), List.of());
        return new TargetSelector(snapshot, new Review(Set.of(), Set.of())).select().selected().stream()
                .map(id -> targets.get(id).absolutePath()).toList();
    }

    private void member(long program, String path) {
        long target = target(path);
        jdbc.update("INSERT INTO program_target VALUES (?, ?, 'r', 'VALID')", program, target);
        jdbc.update("INSERT INTO program_target_evidence VALUES (?, ?, ?)", program, target, data.confirmedEvidence(target));
    }
}
