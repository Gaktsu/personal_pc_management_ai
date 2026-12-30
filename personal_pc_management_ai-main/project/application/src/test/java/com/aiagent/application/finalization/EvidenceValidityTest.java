package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.aiagent.application.finalization.RequestResultView.Storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 근거의 출처나 관계가 바뀌었을 때 의존하는 판단을 확정하지 않거나 재검토로 표시하는지 확인한다. */
class EvidenceValidityTest extends FinalizationTestSupport {

    @ParameterizedTest
    @ValueSource(strings = {"metadata_hash", "direct_metadata_hash", "coverage_hash"})
    void 근거를_수집한_뒤_출처가_바뀌면_판단을_확정하지_않는다(String changedHash) {
        long target = unchanged("\\a");
        long source = unchanged("\\source");
        linkResult(judgeWithoutEvidence(target, "CANDIDATE", "h"), null, tempEvidence(source));
        jdbc.update("UPDATE temp_target_metadata SET " + changedHash + " = 'later' WHERE request_id = ? AND target_id = ?",
                request, source);
        report(List.of(), target);

        assertEvidenceInvalid(complete(), target);
    }

    @Test
    void 수집_당시_지문을_모르면_내용_지문이_있어도_판단을_확정하지_않는다() {
        long target = unchanged("\\a");
        long evidence = tempEvidence(target);
        jdbc.update("UPDATE temp_evidence SET source_metadata_hash = NULL, content_hash = 'h-t' WHERE id = ?", evidence);
        linkResult(judgeWithoutEvidence(target, "CANDIDATE", "h"), null, evidence);
        report(List.of(), target);

        assertEvidenceInvalid(complete(), target);
    }

    @Test
    void 변경으로_표시된_임시_근거를_사용한_판단은_확정하지_않는다() {
        long target = unchanged("\\a");
        long evidence = tempEvidence(target);
        jdbc.update("UPDATE temp_evidence SET validity_status = 'CHANGED' WHERE id = ?", evidence);
        linkResult(judgeWithoutEvidence(target, "CANDIDATE", "h"), null, evidence);
        report(List.of(), target);

        assertEvidenceInvalid(complete(), target);
    }

    @Test
    void 확정_관계의_내용이_바뀌면_의존한_근거와_판단과_그룹을_재검토로_표시한다() {
        long target = unchanged("\\a");
        long relationship = confirmedRelationship("k", target);
        long evidence = relationshipEvidence(relationship);
        long dependent = confirmedOutside("\\dependent");
        previous(dependent, "CANDIDATE", "h", evidence);
        long program = data.confirmedProgram();
        previousMember(program, dependent, evidence);
        // 바뀐 관계의 근거로 만든 다른 관계와 그 관계에 의존한 판단까지 영향을 받는다.
        long indirect = confirmedRelationship("indirect", dependent);
        jdbc.update("INSERT INTO relationship_evidence VALUES (?, ?)", indirect, evidence);
        long indirectDependent = confirmedOutside("\\indirect-dependent");
        previous(indirectDependent, "CANDIDATE", "h", relationshipEvidence(indirect));
        useRelationship(target, tempRelationship("k", "changed", target, null, tempEvidence(target)));

        assertThat(complete().storage()).isEqualTo(Storage.SAVED);

        assertThat(jdbc.queryForMap("SELECT reasoning, validity_status FROM relationship WHERE id = ?", relationship))
                .containsEntry("reasoning", "changed").containsEntry("validity_status", "VALID");
        assertThat(jdbc.queryForObject("SELECT validity_status FROM evidence WHERE id = ?", String.class, evidence))
                .isEqualTo("CHANGED");
        assertThat(resultOf(dependent).get("validity_status")).isEqualTo("NEEDS_REVIEW");
        assertThat(resultOf(indirectDependent).get("validity_status")).isEqualTo("NEEDS_REVIEW");
        assertThat(jdbc.queryForObject("SELECT validity_status FROM program_target WHERE program_id = ?", String.class,
                program)).isEqualTo("NEEDS_REVIEW");
        assertThat(resultOf(target).get("validity_status")).as("새 관계로 만든 판단").isEqualTo("VALID");
    }

    @Test
    void 같은_내용의_관계를_다시_확정하면_의존한_판단을_유지한다() {
        long target = unchanged("\\a");
        long dependent = confirmedOutside("\\dependent");
        previous(dependent, "CANDIDATE", "h", relationshipEvidence(confirmedRelationship("k", target)));
        useRelationship(target, tempRelationship("k", "old", target, null, tempEvidence(target)));

        assertThat(complete().storage()).isEqualTo(Storage.SAVED);

        assertThat(resultOf(dependent).get("validity_status")).isEqualTo("VALID");
    }

    @Test
    void 같은_식별_키의_확정_관계를_근거로_삼는_임시_관계는_순환으로_제외한다() {
        long target = unchanged("\\a");
        long relationship = confirmedRelationship("k", target);
        long evidence = relationshipEvidence(relationship);
        previous(confirmedOutside("\\keeps-evidence"), "CANDIDATE", "h", evidence);
        useRelationship(target, tempRelationship("k", "changed", target, evidence, null));

        assertEvidenceInvalid(complete(), target);

        assertNoSelfReference(relationship);
        assertThat(jdbc.queryForObject("SELECT reasoning FROM relationship WHERE id = ?", String.class, relationship))
                .isEqualTo("old");
    }

    /** 임시 k -> 확정 근거 -> 확정 m -> 확정 근거 -> 확정 k */
    @Test
    void 다른_확정_관계를_거쳐_같은_식별_키로_돌아와도_순환으로_제외한다() {
        long target = unchanged("\\a");
        long relationship = confirmedRelationship("k", target);
        long middle = confirmedRelationship("m", target);
        jdbc.update("INSERT INTO relationship_evidence VALUES (?, ?)", middle, relationshipEvidence(relationship));
        useRelationship(target, tempRelationship("k", "changed", target, relationshipEvidence(middle), null));

        assertEvidenceInvalid(complete(), target);
        assertNoSelfReference(relationship);
    }

    private long unchanged(String path) {
        long target = confirmed(path);
        metadata(target, "h", 5);
        observe(target, "h", 5);
        return target;
    }

    private void useRelationship(long target, long tempRelationship) {
        linkResult(judgeWithoutEvidence(target, "CANDIDATE", "h"), null, tempRelationshipEvidence(tempRelationship));
        report(List.of(), target);
    }

    private RequestResultView complete() {
        return service.complete(request, FinalizationInput.NONE);
    }

    private void assertEvidenceInvalid(RequestResultView view, long target) {
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(view(view, target).notSavedReason()).isEqualTo(ExclusionReason.EVIDENCE_INVALID);
        assertThat(data.count("analysis_result", "target_id = ?", target)).isZero();
    }

    private void assertNoSelfReference(long relationship) {
        assertThat(data.count("relationship_evidence l JOIN evidence e ON e.id = l.evidence_id",
                "l.relationship_id = ? AND e.source_relationship_id = ?", relationship, relationship)).isZero();
    }
}
