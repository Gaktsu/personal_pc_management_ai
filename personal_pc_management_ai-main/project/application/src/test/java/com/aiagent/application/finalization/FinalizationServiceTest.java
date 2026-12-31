package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.aiagent.application.finalization.RequestResultView.ByteTotal;
import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.Grouping;
import com.aiagent.application.finalization.RequestResultView.Storage;
import com.aiagent.application.repository.ProgramMember;
import com.aiagent.core.repository.RequestAccessException;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class FinalizationServiceTest extends FinalizationTestSupport {

    // ---- 정상 완료 ------------------------------------------------------------------------------------

    @Test
    void 정상_완료하면_검증된_결과를_확정하고_임시_데이터를_모두_삭제한다() {
        long parent = discovered("\\app", "DIRECTORY", null);
        long cache = provisional("\\app\\cache", "DIRECTORY", parent);
        observe(cache, "h", 500);
        judge(cache, "CANDIDATE", "h");
        long program = data.provisionalProgram(request);
        report(List.of(group(program, "CACHE", cache)));

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(view.temporaryDataCleaned()).isTrue();
        assertThat(view.grouping()).isEqualTo(Grouping.COMPLETED);
        assertThat(view.candidateBytes()).isEqualTo(new ByteTotal(500, false));
        assertThat(view(view, cache).current().evidence()).hasSize(1);
        assertThat(status(cache)).isEqualTo("CONFIRMED");
        assertThat(status(parent)).as("필요한 조상도 함께 승격").isEqualTo("CONFIRMED");
        assertThat(data.count("target_metadata", "target_id = ?", parent)).isZero();
        assertThat(data.count("target_metadata", "target_id = ? AND size_bytes = 500", cache)).isOne();
        assertThat(resultOf(cache)).containsEntry("purpose", "new").containsEntry("validity_status", "VALID")
                .containsEntry("analyzed_metadata_hash", "h-t").containsEntry("last_validated_metadata_hash", "h-t")
                .as("제출된 999999가 아니라 Java가 계산한 값").containsEntry("estimated_reclaimable_bytes", 500);
        assertThat(data.count("program_target_role", "program_id = ? AND target_id = ? AND relationship_type = 'CACHE'",
                program, cache)).isOne();
        assertThat(data.count("program_target_evidence", "program_id = ?", program)).isOne();
        assertClean();
    }

    @Test
    void 분석할_대상이_없으면_그룹화_없이_정상_완료한다() {
        long target = confirmed("\\small");
        observe(target, "h", 1);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view.grouping()).isEqualTo(Grouping.NOT_REQUIRED);
        assertThat(data.count("target_metadata", "target_id = ?", target)).isOne();
    }

    @Test
    void 범위_밖에서_승인한_대상도_확정하고_범위_밖으로_표시한다() {
        long target = provisional("\\related", "DIRECTORY", null);
        jdbc.update("UPDATE request_target SET scope_type = 'APPROVED_EXPANSION' WHERE request_id = ? AND target_id = ?",
                request, target);
        observe(target, "h", 7);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view(view, target).outsideScope()).isTrue();
        assertThat(status(target)).isEqualTo("CONFIRMED");
        assertThat(data.count("target_metadata", "target_id = ? AND size_bytes = 7", target)).isOne();
    }

    @Test
    void 판단에_사용한_관계와_근거만_확정한다() {
        long target = confirmed("\\a");
        observe(target, "h", 10);
        long used = relationship("used" + root, target);
        relationship("unused" + root, target);
        long evidence = id("INSERT INTO temp_evidence (request_id, type, source, content, collected_at,"
                + " source_temp_relationship_id) VALUES (?, 'RELATIONSHIP', 'rel', 'c', ?, ?)", request, TIME, used);
        linkResult(judgeWithoutEvidence(target, "CANDIDATE", "h"), null, evidence);
        report(List.of(), target);

        assertThat(complete().storage()).isEqualTo(Storage.SAVED);

        assertThat(data.count("relationship", "relationship_key = ?", "used" + root)).isOne();
        assertThat(data.count("relationship", "relationship_key = ?", "unused" + root)).isZero();
        assertThat(data.count("evidence e JOIN relationship r ON r.id = e.source_relationship_id",
                "r.relationship_key = ?", "used" + root)).isOne();
        assertClean();
    }

    @Test
    void 자신을_근거로_삼는_순환_관계는_확정하지_않는다() {
        long target = confirmed("\\a");
        observe(target, "h", 10);
        long relationship = relationship("cycle" + root, target);
        long evidence = id("INSERT INTO temp_evidence (request_id, type, source, content, collected_at,"
                + " source_temp_relationship_id) VALUES (?, 'RELATIONSHIP', 'rel', 'c', ?, ?)", request, TIME, relationship);
        jdbc.update("INSERT INTO temp_relationship_evidence (request_id, relationship_id, temp_evidence_id) VALUES (?, ?, ?)",
                request, relationship, evidence);
        linkResult(judgeWithoutEvidence(target, "CANDIDATE", "h"), null, evidence);

        assertExcluded(complete(), target, ExclusionReason.EVIDENCE_INVALID);
    }

    // ---- 일부 완료 ------------------------------------------------------------------------------------

    @Test
    void 일부_완료하면_완료된_대상만_확정하고_실패한_대상의_이전_판단은_재검토로_표시한다() {
        long done = confirmed("\\done");
        observe(done, "h", 10);
        judge(done, "CANDIDATE", "h");
        long failed = confirmed("\\failed");
        metadata(failed, "old", 5);
        previous(failed, "CANDIDATE", "old");
        observe(failed, "old", 5);
        assign(failed, "NOT_ANALYZED");
        report(List.of(), done);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(resultOf(done)).containsEntry("purpose", "new");
        assertThat(resultOf(failed)).containsEntry("purpose", "old").containsEntry("validity_status", "NEEDS_REVIEW");
        assertThat(view(view, failed).previous().validity().name()).isEqualTo("NEEDS_REVIEW");
        assertClean();
    }

    @Test
    void 한도에_도달하면_일부_완료로_분류한다() {
        observe(confirmed("\\a"), "h", 1);

        RequestResultView view = service.complete(request, new FinalizationInput(true, Set.of(), Set.of()));

        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
    }

    @Test
    void 정상적으로_제외한_대상과_분석하지_못한_대상을_구분한다() {
        long excluded = confirmed("\\small");
        observe(excluded, "h", 1);
        long system = confirmed("\\system");
        observe(system, "h", 1);
        jdbc.update("UPDATE temp_target_metadata SET protection_status = 'PROTECTED' WHERE target_id = ?", system);
        jdbc.update("UPDATE request_target SET analysis_status = 'NOT_ANALYZED' WHERE target_id = ?", system);

        assertThat(complete().completion()).isEqualTo(Completion.COMPLETED);

        createRequest();
        long skipped = confirmed("\\skipped");
        observe(skipped, "h", 1);
        jdbc.update("UPDATE request_target SET analysis_status = 'NOT_ANALYZED', failure_reason = '단계 예산 소진'"
                + " WHERE target_id = ?", skipped);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(view(view, skipped).analysisStatus().name()).isEqualTo("NOT_ANALYZED");
    }

    @Test
    void 탐색에_실패한_대상과_상위_폴더는_기존_정보를_유지한다() {
        long parent = confirmed("\\p");
        long child = confirmed("\\p\\child");
        long sibling = confirmed("\\p\\sibling");
        for (long target : List.of(parent, child, sibling)) {
            metadata(target, "old", 5);
            previous(target, "CANDIDATE", "old", data.confirmedEvidence(target));
        }
        observe(parent, "changed", 50);
        judge(parent, "NOT_CANDIDATE", "changed");
        observeFailure(child);
        observe(sibling, "new", 7);
        judge(sibling, "NOT_CANDIDATE", "new");
        report(List.of(), sibling);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(view(view, parent).notSavedReason()).isEqualTo(ExclusionReason.OBSERVATION_INCOMPLETE);
        assertThat(view(view, parent).scanIncomplete()).isTrue();
        for (long target : List.of(parent, child)) {
            assertThat(resultOf(target)).containsEntry("purpose", "old").containsEntry("validity_status", "VALID");
            assertThat(data.count("target_metadata", "target_id = ? AND metadata_hash = 'old-t'", target)).isOne();
        }
        assertThat(resultOf(sibling)).as("영향을 받지 않은 대상은 갱신").containsEntry("purpose", "new");
    }

    @Test
    void 분석하지_않은_변경_대상은_관찰값만_갱신하고_이전_판단을_재검토로_표시한다() {
        long target = confirmed("\\a");
        metadata(target, "old", 5);
        previous(target, "CANDIDATE", "old", data.confirmedEvidence(target));
        observe(target, "new", 3);

        complete();

        assertThat(data.count("target_metadata", "target_id = ? AND metadata_hash = 'new-t' AND size_bytes = 3", target)).isOne();
        assertThat(resultOf(target)).containsEntry("purpose", "old").containsEntry("validity_status", "NEEDS_REVIEW")
                .containsEntry("last_validated_metadata_hash", "old-t");
        assertThat(jdbc.queryForObject("SELECT validity_status FROM evidence WHERE source_target_id = ?", String.class, target))
                .isEqualTo("CHANGED");
    }

    // ---- 확정 제외 ------------------------------------------------------------------------------------

    @Test
    void 재검토가_필요한_대상은_확정하지_않는다() {
        long flagged = confirmed("\\flagged");
        observe(flagged, "h", 1);
        judge(flagged, "CANDIDATE", "h");
        jdbc.update("UPDATE request_target SET reanalysis_required = 1 WHERE request_id = ? AND target_id = ?", request, flagged);
        long reviewed = confirmed("\\reviewed");
        observe(reviewed, "h", 1);
        long result = judge(reviewed, "CANDIDATE", "h");
        jdbc.update("UPDATE temp_analysis_result SET review_status = 'NEEDS_REVIEW' WHERE id = ?", result);

        RequestResultView view = complete();

        assertExcluded(view, flagged, ExclusionReason.REVIEW_REQUIRED);
        assertExcluded(view, reviewed, ExclusionReason.REVIEW_REQUIRED);
        assertThat(view.candidateBytes()).isEqualTo(new ByteTotal(0, false));
    }

    @Test
    void 검증에_실패한_판단은_이유와_함께_확정에서_제외한다() {
        long changed = confirmed("\\changed");
        observe(changed, "now", 1);
        judge(changed, "CANDIDATE", "analyzed");
        long noEvidence = confirmed("\\no-evidence");
        observe(noEvidence, "h", 1);
        judgeWithoutEvidence(noEvidence, "CANDIDATE", "h");
        long system = confirmed("\\system");
        observe(system, "h", 1);
        judge(system, "CANDIDATE", "h");
        long unknown = confirmed("\\unknown");
        observe(unknown, "h", 1);
        judge(unknown, "CANDIDATE", "h");
        jdbc.update("UPDATE temp_target_metadata SET protection_status = 'PROTECTED' WHERE target_id = ?", system);
        jdbc.update("UPDATE temp_target_metadata SET protection_status = 'UNKNOWN' WHERE target_id = ?", unknown);

        RequestResultView view = complete();

        assertExcluded(view, changed, ExclusionReason.FINGERPRINT_MISMATCH);
        assertExcluded(view, noEvidence, ExclusionReason.EVIDENCE_INVALID);
        assertExcluded(view, system, ExclusionReason.PROTECTION_POLICY);
        assertExcluded(view, unknown, ExclusionReason.PROTECTION_POLICY);
    }

    @Test
    void 기존_대상의_삭제가_확인되지_않으면_같은_경로의_새_대상을_확정하지_않는다() {
        long existing = confirmedOutside("\\a");
        long added = provisional("\\a", "FILE", null);
        observe(added, "h", 1);
        judge(added, "CANDIDATE", "h");

        RequestResultView view = complete();

        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(view(view, added).notSavedReason()).isEqualTo(ExclusionReason.PATH_CONFLICT);
        assertThat(status(existing)).isEqualTo("CONFIRMED");
        assertThat(data.count("target", "id = ?", added)).isZero();
    }

    // ---- 유효성 검토 -----------------------------------------------------------------------------------

    @Test
    void 영향이_없다고_확인되면_분석_지문은_유지하고_검토_지문만_갱신한다() {
        long target = confirmed("\\a");
        metadata(target, "old", 5);
        previous(target, "CANDIDATE", "old", data.confirmedEvidence(target));
        observe(target, "deep-changed", "old-d", "old-c", 80);

        RequestResultView view = service.complete(request, new FinalizationInput(false, Set.of(target), Set.of()));

        assertThat(resultOf(target)).containsEntry("validity_status", "VALID").containsEntry("purpose", "old")
                .containsEntry("analyzed_metadata_hash", "old-t").containsEntry("analyzed_at", "2026-01-01T00:00:00Z")
                .containsEntry("last_validated_metadata_hash", "deep-changed").containsEntry("estimated_reclaimable_bytes", 80);
        assertThat(resultOf(target).get("last_validated_at")).isNotEqualTo("2026-01-01T00:00:00Z");
        assertThat(view.candidateBytes()).isEqualTo(new ByteTotal(80, false));
    }

    @Test
    void 영향_없음을_확인하지_않은_하위_변경은_재검토로_표시한다() {
        long target = confirmed("\\a");
        metadata(target, "old", 5);
        previous(target, "CANDIDATE", "old", data.confirmedEvidence(target));
        observe(target, "deep-changed", "old-d", "old-c", 80);

        complete();

        assertThat(resultOf(target)).containsEntry("validity_status", "NEEDS_REVIEW")
                .containsEntry("last_validated_metadata_hash", "old-t").containsEntry("estimated_reclaimable_bytes", 1);
    }

    @Test
    void 직속_항목이_변경되면_영향_없음으로_전달해도_재검토로_표시한다() {
        long target = confirmed("\\a");
        metadata(target, "old", 5);
        previous(target, "CANDIDATE", "old", data.confirmedEvidence(target));
        observe(target, "new", 80);

        service.complete(request, new FinalizationInput(false, Set.of(target), Set.of()));

        assertThat(resultOf(target)).containsEntry("validity_status", "NEEDS_REVIEW");
    }

    @Test
    void 좁은_범위의_보류_판단으로_확인하지_못한_기존_판단을_덮어쓰지_않는다() {
        long outside = confirmedOutside("\\outside");
        long target = confirmed("\\a");
        metadata(target, "h", 5);
        previous(target, "CANDIDATE", "h", data.confirmedEvidence(outside));
        observe(target, "h", 5);
        judge(target, "ON_HOLD", "h");

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(resultOf(target)).containsEntry("decision_status", "CANDIDATE")
                .containsEntry("validity_status", "EVIDENCE_UNVERIFIED");
        assertThat(view(view, target).current().decision().name()).isEqualTo("ON_HOLD");
        assertThat(view(view, target).previous().decision().name()).isEqualTo("CANDIDATE");
    }

    @Test
    void 프로그램_설치_정보가_변경되면_범위_밖의_의존_판단도_재검토로_표시한다() {
        long program = data.confirmedProgram();
        jdbc.update("INSERT INTO program_metadata VALUES (?, '1.0', NULL, 'INSTALLED', ?, NULL)", program, TIME);
        long evidence = id("INSERT INTO evidence (type, source, content, source_program_id, collected_at, validity_status)"
                + " VALUES ('INSTALLED_PROGRAM', 's', 'c', ?, ?, 'VALID')", program, TIME);
        long outside = confirmedOutside("\\outside");
        previous(outside, "PROGRAM_REMOVAL_ONLY", "h", evidence);
        previousMember(program, outside, evidence);
        jdbc.update("INSERT INTO temp_program_observation VALUES (?, ?, NULL, NULL, 'REMOVED_CONFIRMED', ?, NULL,"
                + " 'CHANGED')", request, program, TIME);

        complete();

        assertThat(resultOf(outside)).containsEntry("validity_status", "NEEDS_REVIEW");
        assertThat(memberValidity(program, outside)).isEqualTo("NEEDS_REVIEW");
        assertThat(data.count("program_metadata", "program_id = ? AND installation_status = 'REMOVED_CONFIRMED'", program)).isOne();
    }

    // ---- 삭제와 유형 교체 --------------------------------------------------------------------------------

    @Test
    void 폴더가_같은_경로의_파일로_바뀌면_하위까지_삭제하고_새_ID를_확정한다() {
        long oldFolder = confirmed("\\old");
        long oldChild = confirmedOutside("\\old\\child");
        long similarName = confirmedOutside("\\old2");
        long shared = data.confirmedEvidence(oldChild);
        for (long target : List.of(oldFolder, oldChild)) {
            metadata(target, "h", 5);
            previous(target, "CANDIDATE", "h", shared);
        }
        long dependent = confirmedOutside("\\dependent");
        previous(dependent, "CANDIDATE", "h", shared);
        long program = data.confirmedProgram();
        previousMember(program, oldChild, shared);
        long relationship = data.confirmedRelationship(oldChild);
        observeDeleted(oldFolder);
        long file = provisional("\\old", "FILE", null);
        observe(file, "f", 70);
        judge(file, "CANDIDATE", "f");
        report(List.of(), file);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(view(view, oldFolder).deleted()).isTrue();
        assertThat(data.count("target", "id IN (?, ?)", oldFolder, oldChild)).isZero();
        assertThat(status(similarName)).isEqualTo("CONFIRMED");
        assertThat(data.count("target", "id = ? AND type = 'FILE' AND registration_status = 'CONFIRMED'", file)).isOne();
        assertThat(data.count("program_target", "target_id = ?", oldChild)).isZero();
        assertThat(data.count("relationship", "id = ?", relationship)).isZero();
        assertThat(resultOf(dependent)).as("삭제된 근거를 쓰는 다른 판단").containsEntry("validity_status", "NEEDS_REVIEW");
        assertThat(jdbc.queryForMap("SELECT * FROM evidence WHERE id = ?", shared)).containsEntry("validity_status", "CHANGED")
                .containsEntry("source", "s").containsEntry("source_target_id", null);
        assertClean();
    }

    @Test
    void 삭제되었다는_폴더_안에_존재가_확인된_대상이_있으면_삭제하지_않는다() {
        long folder = confirmed("\\old");
        long child = confirmed("\\old\\child");
        observeDeleted(folder);
        observe(child, "h", 1);
        long folderWithNewChild = confirmed("\\old2");
        observeDeleted(folderWithNewChild);
        observe(provisional("\\old2\\new", "DIRECTORY", null), "h", 1);
        long gone = confirmed("\\gone");
        observeDeleted(gone);

        RequestResultView view = complete();

        assertThat(view.completion()).as("모순된 관찰은 미완료").isEqualTo(Completion.PARTIALLY_COMPLETED);
        for (long target : List.of(folder, folderWithNewChild)) {
            assertThat(status(target)).isEqualTo("CONFIRMED");
            assertThat(view(view, target).deleted()).isFalse();
            assertThat(view(view, target).scanIncomplete()).isTrue();
        }
        assertThat(status(child)).isEqualTo("CONFIRMED");
        assertThat(view(view, gone).deleted()).isTrue();
        assertThat(data.count("target", "id = ?", gone)).isZero();
    }

    @Test
    void 파일이_폴더로_바뀌면_새_하위_대상이_있어도_기존_파일을_삭제한다() {
        long file = id("INSERT INTO target (name, type, registration_status, absolute_path, volume_id) VALUES ('t', 'FILE', 'CONFIRMED', ?, 'v')",
                root + "\\x");
        data.allow(request, file);
        observeDeleted(file);
        long folder = provisional("\\x", "DIRECTORY", null);
        long child = provisional("\\x\\child", "FILE", folder);
        observe(folder, "h", 1);
        observe(child, "h", 1);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view(view, file).deleted()).isTrue();
        assertThat(data.count("target", "id = ?", file)).isZero();
        assertThat(status(folder)).isEqualTo("CONFIRMED");
        assertThat(parentOf(child)).isEqualTo(folder);
    }

    @Test
    void 부모가_나중에_확정되면_기존_하위_대상과_연결한다() {
        long child = confirmedOutside("\\p\\child");
        long grandchild = confirmedOutside("\\p\\x\\deep");
        long top = confirmedOutside("");
        long parent = provisional("\\p", "DIRECTORY", null);
        observe(parent, "h", 1);

        complete();

        assertThat(parentOf(child)).isEqualTo(parent);
        assertThat(parentOf(parent)).isEqualTo(top);
        assertThat(parentOf(grandchild)).as("바로 아래가 아닌 대상").isNull();
    }

    // ---- 그룹 ----------------------------------------------------------------------------------------

    @Test
    void 캐시만_분석해도_검토하지_않은_기존_그룹_구성원은_유지한다() {
        long program = data.confirmedProgram();
        long main = confirmedOutside("\\main");
        long config = confirmed("\\config");
        long cache = confirmed("\\cache");
        for (long target : List.of(main, config, cache)) {
            previousMember(program, target, data.confirmedEvidence(null));
        }
        observe(config, "h", 1);
        observe(cache, "h", 9);
        judge(cache, "CANDIDATE", "h");
        report(List.of(group(program, "CACHE", cache)), config);

        complete();

        assertThat(jdbc.queryForList("SELECT target_id FROM program_target WHERE program_id = ? ORDER BY target_id",
                Long.class, program)).containsExactly(main, config, cache);
        assertThat(jdbc.queryForObject("SELECT reasoning FROM program_target WHERE target_id = ?", String.class, main)).isEqualTo("old");
        assertThat(jdbc.queryForObject("SELECT reasoning FROM program_target WHERE target_id = ?", String.class, cache)).isEqualTo("new");
    }

    @Test
    void 관계가_없다고_확인되고_보고에서_검토된_구성원만_제거한다() {
        long program = data.confirmedProgram();
        long reviewed = confirmed("\\reviewed");
        long notReviewed = confirmed("\\not-reviewed");
        long cache = confirmed("\\cache");
        previousMember(program, reviewed);
        previousMember(program, notReviewed);
        for (long target : List.of(reviewed, notReviewed, cache)) {
            observe(target, "h", 1);
        }
        judge(cache, "CANDIDATE", "h");
        report(List.of(group(program, "CACHE", cache)), reviewed);

        service.complete(request, new FinalizationInput(false, Set.of(),
                Set.of(new ProgramMember(program, reviewed), new ProgramMember(program, notReviewed))));

        assertThat(jdbc.queryForList("SELECT target_id FROM program_target WHERE program_id = ? ORDER BY target_id",
                Long.class, program)).containsExactly(notReviewed, cache);
        assertThat(status(reviewed)).as("대상 자체는 삭제하지 않음").isEqualTo("CONFIRMED");
    }

    @Test
    void 무효한_보고나_맞지_않는_보고로는_그룹을_확정하지_않는다() {
        long program = data.confirmedProgram();
        long cache = confirmed("\\cache");
        observe(cache, "h", 9);
        judge(cache, "CANDIDATE", "h");
        long report = report(List.of(group(program, "CACHE", cache)));
        jdbc.update("UPDATE temp_grouping_report SET validation_status = 'INVALIDATED' WHERE id = ?", report);

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(view.grouping()).isEqualTo(Grouping.INCOMPLETE);
        assertThat(view.groups()).singleElement().satisfies(g -> assertThat(g.confirmed()).isFalse());
        assertThat(data.count("program_target", "program_id = ?", program)).isZero();
        assertThat(resultOf(cache)).as("독립적으로 완료된 판단은 확정").containsEntry("purpose", "new");
    }

    @Test
    void 보고에_분석한_대상이_빠지면_그룹화_미완료로_처리한다() {
        long cache = confirmed("\\cache");
        long omitted = confirmed("\\omitted");
        for (long target : List.of(cache, omitted)) {
            observe(target, "h", 9);
            judge(target, "CANDIDATE", "h");
        }
        long program = data.confirmedProgram();
        report(List.of(group(program, "CACHE", cache)));

        assertThat(complete().grouping()).isEqualTo(Grouping.INCOMPLETE);
        assertThat(data.count("program_target", "program_id = ?", program)).isZero();
    }

    // ---- 중단과 전체 오류 --------------------------------------------------------------------------------

    @Test
    void 사용자가_중단하면_확정_데이터를_바꾸지_않고_임시_데이터만_정리한다() {
        long target = prepareReplacement();
        var before = confirmedRowsOutsideRequest();

        RequestResultView view = service.cancel(request);

        assertThat(view.completion()).isEqualTo(Completion.CANCELLED);
        assertThat(view.storage()).isEqualTo(Storage.NOT_APPLIED);
        assertThat(view.temporaryDataCleaned()).isTrue();
        assertThat(view(view, target).current().purpose()).as("정리 전에 확보한 화면 결과").isEqualTo("new");
        assertThat(view(view, target).previous().validity().name()).isEqualTo("VALID");
        assertThat(confirmedRowsOutsideRequest()).isEqualTo(before);
        assertClean();
    }

    @Test
    void 전체_분석_불가_오류이면_확정_데이터를_바꾸지_않고_이유를_표시한다() {
        prepareReplacement();
        var before = confirmedRowsOutsideRequest();

        RequestResultView view = service.fail(request, "LLM 연결 불가");

        assertThat(view.completion()).isEqualTo(Completion.FAILED);
        assertThat(view.message()).isEqualTo("LLM 연결 불가");
        assertThat(view.storage()).isEqualTo(Storage.NOT_APPLIED);
        assertThat(confirmedRowsOutsideRequest()).isEqualTo(before);
        assertClean();
    }

    @Test
    void 임시_데이터_정리에_실패해도_화면_결과를_제공하고_다시_정리할_수_있다() {
        prepareReplacement();
        doThrow(new DataIntegrityViolationException("주입한 오류")).doCallRealMethod().when(cleanup).deleteRequest(request);

        RequestResultView first = service.cancel(request);

        assertThat(first.completion()).isEqualTo(Completion.CANCELLED);
        assertThat(first.temporaryDataCleaned()).isFalse();
        assertThat(requestStatus()).as("정리 전이라도 제출은 차단").isEqualTo("ENDED");
        assertThat(service.cancel(request).temporaryDataCleaned()).isTrue();
        assertClean();
    }

    // ---- 실패와 롤백 -----------------------------------------------------------------------------------

    @Test
    void 확정_중간에_실패하면_전체를_롤백하고_이전_정보를_유지한다() {
        prepareReplacement();
        var confirmedBefore = snapshot(CONFIRMED_TABLES);
        long temporaryBefore = temporaryRows();
        doAnswer(call -> {
            call.callRealMethod();
            throw new DataIntegrityViolationException("주입한 오류");
        }).when(results).save(any(), any());

        RequestResultView view = complete();

        assertThat(view.storage()).isEqualTo(Storage.SAVE_FAILED);
        assertThat(view.temporaryDataCleaned()).isFalse();
        assertThat(snapshot(CONFIRMED_TABLES)).isEqualTo(confirmedBefore);
        assertThat(temporaryRows()).isEqualTo(temporaryBefore);
    }

    @Test
    void 저장에_실패하면_화면에도_저장되지_않은_상태로_표시한다() {
        long replaced = prepareReplacement();
        long changed = confirmed("\\changed");
        metadata(changed, "old", 5);
        previous(changed, "CANDIDATE", "old", data.confirmedEvidence(changed));
        observe(changed, "new", 6);
        doThrow(new DataIntegrityViolationException("주입한 오류")).when(results).save(any(), any());

        RequestResultView view = complete();

        assertThat(view.storage()).isEqualTo(Storage.SAVE_FAILED);
        assertThat(view(view, replaced).current().purpose()).isEqualTo("new");
        for (long target : List.of(replaced, changed)) {
            assertThat(view(view, target).previous().purpose()).isEqualTo(resultOf(target).get("purpose")).isEqualTo("old");
            assertThat(view(view, target).previous().validity().name()).isEqualTo(resultOf(target).get("validity_status"))
                    .isEqualTo("VALID");
        }
        assertThat(view.groups()).singleElement().satisfies(g -> assertThat(g.confirmed()).isFalse());
    }

    @Test
    void 마지막_요청_삭제에서_실패해도_확정과_정리를_모두_롤백한다() {
        prepareReplacement();
        var confirmedBefore = snapshot(CONFIRMED_TABLES);
        long temporaryBefore = temporaryRows();
        doThrow(new DataIntegrityViolationException("주입한 오류")).when(cleanup).deleteRequestRow(anyLong());

        assertThat(complete().storage()).isEqualTo(Storage.SAVE_FAILED);

        assertThat(snapshot(CONFIRMED_TABLES)).isEqualTo(confirmedBefore);
        assertThat(temporaryRows()).isEqualTo(temporaryBefore);
    }

    /** 확정 데이터와 요청의 모든 임시 테이블에 차례로 DB 오류를 일으킨다. */
    @Test
    void 어느_테이블의_변경이_실패해도_전체를_롤백한다() {
        prepareReplacementWithRelationships();
        jdbc.update("UPDATE analysis_request SET status = 'ENDED', end_type = 'COMPLETE' WHERE id = ?", request);
        var confirmedBefore = snapshot(CONFIRMED_TABLES);
        long temporaryBefore = temporaryRows();
        List<String> changes = new ArrayList<>(List.of("UPDATE ON target", "DELETE ON target", "UPDATE ON program",
                "INSERT ON target_metadata", "DELETE ON target_metadata", "INSERT ON program_metadata",
                "UPDATE ON program_metadata", "INSERT ON evidence", "UPDATE ON evidence", "DELETE ON evidence",
                "INSERT ON analysis_result", "UPDATE ON analysis_result", "DELETE ON analysis_result",
                "INSERT ON analysis_evidence", "DELETE ON analysis_evidence", "INSERT ON program_target",
                "UPDATE ON program_target", "DELETE ON program_target", "INSERT ON program_target_role",
                "DELETE ON program_target_role", "INSERT ON program_target_evidence", "DELETE ON program_target_evidence",
                "INSERT ON relationship", "UPDATE ON relationship", "DELETE ON relationship", "INSERT ON relationship_target",
                "DELETE ON relationship_target", "INSERT ON relationship_evidence", "DELETE ON relationship_evidence",
                "DELETE ON analysis_request"));
        jdbc.queryForList("SELECT m.name FROM sqlite_master m JOIN pragma_table_info(m.name) c"
                + " WHERE m.type = 'table' AND c.name = 'request_id'", String.class).forEach(table -> {
                    assertThat(data.count(table, "request_id = ?", request)).as("정리할 행이 있는 " + table).isPositive();
                    changes.add("DELETE ON " + table);
                });
        for (String change : changes) {
            jdbc.update("UPDATE analysis_request SET status = 'ANALYZING' WHERE id = ?", request);
            jdbc.execute("CREATE TRIGGER inject_failure BEFORE " + change + " BEGIN SELECT RAISE(ABORT, '주입한 오류'); END");
            try {
                assertThat(complete().storage()).as(change).isEqualTo(Storage.SAVE_FAILED);
            } finally {
                jdbc.execute("DROP TRIGGER inject_failure");
            }
            assertThat(snapshot(CONFIRMED_TABLES)).as(change).isEqualTo(confirmedBefore);
            assertThat(temporaryRows()).as(change).isEqualTo(temporaryBefore);
        }
        jdbc.update("UPDATE analysis_request SET status = 'ANALYZING' WHERE id = ?", request);
        assertThat(complete().storage()).as("오류가 없으면 성공").isEqualTo(Storage.SAVED);
    }

    @Test
    void 저장에_실패한_요청은_확정하지_않고_정리할_수_있다() {
        prepareReplacement();
        doThrow(new DataIntegrityViolationException("주입한 오류")).when(results).save(any(), any());
        complete();

        assertThatThrownBy(this::complete).isInstanceOf(RequestAccessException.class);
        assertThat(service.fail(request, "저장 실패").temporaryDataCleaned()).isTrue();
        assertClean();
    }

    // ---- 재검증과 경합 ----------------------------------------------------------------------------------

    @Test
    void 이미_종료된_요청은_다시_확정할_수_없다() {
        observe(confirmed("\\a"), "h", 1);
        complete();

        assertThatThrownBy(this::complete).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> service.cancel(request)).isInstanceOf(RequestAccessException.class);
    }

    @Test
    void 두_곳에서_동시에_확정해도_한_번만_반영한다() {
        long target = confirmed("\\a");
        observe(target, "h", 1);
        judge(target, "CANDIDATE", "h");
        report(List.of(), target);

        var attempts = List.of(CompletableFuture.supplyAsync(this::tryComplete), CompletableFuture.supplyAsync(this::tryComplete));

        assertThat(attempts.stream().map(CompletableFuture::join)).containsExactlyInAnyOrder("SAVED", "REJECTED");
        assertThat(data.count("analysis_result", "target_id = ?", target)).isOne();
        assertThat(data.count("evidence", "source_target_id = ?", target)).isOne();
    }

    @Test
    void 취소가_먼저_기록되면_완료를_호출해도_확정하지_않는다() {
        long target = prepareReplacement();
        control.requestCancel(request, Instant.now());

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.CANCELLED);
        assertThat(resultOf(target)).containsEntry("purpose", "old");
        assertClean();
    }

    @Test
    void 확정이_먼저_시작되면_이후의_취소를_차단한다() {
        prepareReplacement();
        AtomicBoolean cancelled = new AtomicBoolean(true);
        service = interruptedBy(() -> cancelled.set(control.requestCancel(request, Instant.now())));

        assertThat(complete().storage()).isEqualTo(Storage.SAVED);

        assertThat(cancelled).isFalse();
    }

    @Test
    void 계획을_만든_뒤_제출_정보가_바뀌면_확정하지_않는다() {
        long target = prepareReplacement();
        var before = snapshot(CONFIRMED_TABLES);
        service = interruptedBy(() -> jdbc.update(
                "UPDATE temp_analysis_result SET purpose = 'tampered' WHERE request_id = ? AND target_id = ?", request, target));

        assertThat(complete().storage()).isEqualTo(Storage.SAVE_FAILED);

        assertThat(snapshot(CONFIRMED_TABLES)).isEqualTo(before);
    }

    @Test
    void 다른_트랜잭션_안에서는_실행할_수_없다() {
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> complete()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(requestStatus()).isEqualTo("ANALYZING");
    }

    // ---- 도우미 --------------------------------------------------------------------------------------

    private RequestResultView complete() {
        return service.complete(request, FinalizationInput.NONE);
    }

    private String tryComplete() {
        try {
            return complete().storage().name();
        } catch (RequestAccessException e) {
            return "REJECTED";
        }
    }

    /** 기존 판단의 교체, 새 대상 승격, 기존 대상 삭제가 모두 필요한 요청. 판단이 교체되는 대상을 반환한다. */
    private long prepareReplacement() {
        long target = confirmed("\\replaced");
        metadata(target, "old", 5);
        previous(target, "NOT_CANDIDATE", "old", data.confirmedEvidence(target));
        observe(target, "new", 50);
        judge(target, "CANDIDATE", "new");
        long deleted = confirmed("\\deleted");
        metadata(deleted, "old", 5);
        observeDeleted(deleted);
        long added = provisional("\\added", "DIRECTORY", null);
        observe(added, "h", 7);
        judge(added, "CANDIDATE", "h");
        report(List.of(group(data.provisionalProgram(request), "CACHE", target)), added);
        return target;
    }

    /** 관계의 추가·변경·삭제와 프로그램 관찰값의 추가·변경까지 필요하고, 모든 임시 테이블에 행이 있는 요청 */
    private void prepareReplacementWithRelationships() {
        long target = prepareReplacement();
        long result = jdbc.queryForObject("SELECT id FROM temp_analysis_result WHERE request_id = ? AND target_id = ?",
                Long.class, request, target);
        linkResult(result, null, tempRelationshipEvidence(tempRelationship("new", "new", target, null, tempEvidence(target))));
        confirmedRelationship("same", target);
        linkResult(result, null, tempRelationshipEvidence(tempRelationship("same", "changed", target, null, tempEvidence(target))));

        long deleted = jdbc.queryForObject("SELECT target_id FROM temp_target_metadata WHERE request_id = ?"
                + " AND change_status = 'DELETED_CONFIRMED'", Long.class, request);
        long deletedEvidence = data.confirmedEvidence(deleted);
        previous(deleted, "CANDIDATE", "old", deletedEvidence);
        confirmedRelationship("deleted", deleted);
        long program = data.confirmedProgram();
        previousMember(program, deleted, deletedEvidence);
        jdbc.update("INSERT INTO program_target_role VALUES (?, ?, 'CACHE')", program, deleted);
        long dependent = confirmedOutside("\\dependent");
        previous(dependent, "CANDIDATE", "old", deletedEvidence);
        previousMember(program, dependent, deletedEvidence);

        jdbc.update("INSERT INTO program_metadata VALUES (?, '1.0', NULL, 'INSTALLED', ?, NULL)", program, TIME);
        jdbc.update("INSERT INTO temp_program_observation VALUES (?, ?, '2.0', NULL, 'INSTALLED', ?, NULL, 'CHANGED')",
                request, program, TIME);
        jdbc.update("INSERT INTO temp_program_observation VALUES (?, ?, '1.0', NULL, 'INSTALLED', ?, NULL,"
                + " 'NEW_OBSERVATION')", request, data.provisionalProgram(request), TIME);
        jdbc.update("INSERT INTO request_budget VALUES (?, 'QUERY', 1, 0, 'REQUEST', 'r')", request);
        jdbc.update("INSERT INTO submission_receipt VALUES (?, 's', 't', 'h', '1')", request);
        jdbc.update("INSERT INTO temp_program_source VALUES (?, 'HKLM_64', 'SUCCESS', NULL, 2, ?)", request, TIME);
    }

    private long relationship(String key, long target) {
        long id = id("INSERT INTO temp_relationship (request_id, relationship_type, reasoning, grouping_revision, review_status,"
                + " relationship_key, submission_id, batch_id) VALUES (?, 'example', 'r', 0, 'VALID', ?, ?, ?)", request, key, key, batch);
        jdbc.update("INSERT INTO temp_relationship_target VALUES (?, ?, ?, 'OWNER')", request, id, target);
        jdbc.update("INSERT INTO temp_relationship_evidence (request_id, relationship_id, temp_evidence_id) VALUES (?, ?, ?)",
                request, id, tempEvidence(target));
        return id;
    }

    private Map<String, List<Map<String, Object>>> confirmedRowsOutsideRequest() {
        var rows = snapshot(CONFIRMED_TABLES);
        rows.values().forEach(list -> list.removeIf(row -> row.get("created_request_id") != null));
        return rows;
    }

    private void assertExcluded(RequestResultView view, long target, ExclusionReason reason) {
        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(view(view, target).notSavedReason()).isEqualTo(reason);
        assertThat(data.count("analysis_result", "target_id = ?", target)).isZero();
    }

    private void assertClean() {
        assertThat(temporaryRows()).isZero();
        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
    }

    private String status(long target) {
        return jdbc.queryForObject("SELECT registration_status FROM target WHERE id = ?", String.class, target);
    }

    private Long parentOf(long target) {
        return jdbc.queryForObject("SELECT parent_id FROM target WHERE id = ?", Long.class, target);
    }

    private String requestStatus() {
        return jdbc.queryForObject("SELECT status FROM analysis_request WHERE id = ?", String.class, request);
    }

    private String memberValidity(long program, long target) {
        return jdbc.queryForObject("SELECT validity_status FROM program_target WHERE program_id = ? AND target_id = ?",
                String.class, program, target);
    }
}
