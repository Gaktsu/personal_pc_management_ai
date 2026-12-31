package com.aiagent.application.collection;

import static com.aiagent.core.model.ProgramSource.HKLM_64;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.aiagent.application.repository.RequestCleanupRepository;
import com.aiagent.core.model.ProgramChangeStatus;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.testing.FakeUninstallRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** 메모리에 만든 설치 목록으로 조회, 선별, 확정까지의 흐름을 확인한다. */
class ProgramCollectionTest extends CollectionTestSupport {

    @TestConfiguration
    static class RegistryConfiguration {
        @Bean
        @Primary
        FakeUninstallRegistry registry() {
            return new FakeUninstallRegistry();
        }
    }

    @Autowired FakeUninstallRegistry registry;
    @Autowired RequestCleanupRepository cleanup;

    @BeforeEach
    void installApp() {
        registry.clear();
        jdbc.queryForList("SELECT id FROM analysis_request", Long.class).forEach(cleanup::deleteRequest);
        clearConfirmedData();
        jdbc.update("DELETE FROM program_metadata");
        jdbc.update("DELETE FROM program");
        write("app/a.bin", 100);
        write("other/b.bin", 100);
        registry.install(HKLM_64, "app", "App", "1", "C:\\Elsewhere");
    }

    @Test
    void 설치_정보가_그대로이면_기존_판단을_재사용한다() {
        confirmWithPrograms();
        judge("app", programEvidence());

        assertThat(nextRequest().changes()).containsOnlyKeys(ProgramChangeStatus.UNCHANGED);

        assertThat(select().decisions()).containsEntry(target("app"), TargetSelection.REUSED);
        complete();
        assertThat(validity("app")).isEqualTo("VALID");
    }

    @Test
    void 설치_정보가_바뀌면_의존하는_판단과_같은_그룹을_다시_분석한다() {
        confirmWithPrograms();
        judge("app", programEvidence());
        judge("other");
        member("app");
        member("other");
        registry.install(HKLM_64, "app", "App", "2", "C:\\Elsewhere");

        assertThat(nextRequest().changes()).containsOnlyKeys(ProgramChangeStatus.CHANGED);

        assertThat(select().decisions()).containsEntry(target("app"), TargetSelection.REANALYZE)
                .containsEntry(target("other"), TargetSelection.REANALYZE);
        complete();
        assertThat(validity("app")).isEqualTo("NEEDS_REVIEW");
        assertThat(validity("other")).isEqualTo("NEEDS_REVIEW");
        assertThat(metadata()).containsEntry("version", "2");
    }

    @Test
    void 제거_가능성이_있으면_재검토하지만_확정_설치_정보는_유지한다() {
        confirmWithPrograms();
        judge("app", programEvidence());
        judge("other");
        Map<String, Object> before = metadata();
        registry.remove(HKLM_64, "app");

        assertThat(nextRequest().changes()).containsOnlyKeys(ProgramChangeStatus.REMOVAL_SUSPECTED);

        assertThat(select().decisions()).containsEntry(target("app"), TargetSelection.REANALYZE)
                .containsEntry(target("other"), TargetSelection.REUSED);
        complete();
        assertThat(validity("app")).isEqualTo("NEEDS_REVIEW");
        assertThat(metadata()).isEqualTo(before);
    }

    @Test
    void 조회에_실패하면_변경으로_보지_않고_근거_미확인으로_남긴다() {
        confirmWithPrograms();
        judge("app", programEvidence());
        Map<String, Object> before = metadata();
        registry.fail(HKLM_64, "WIN32_5");

        ProgramCollectionResult result = nextRequest();

        assertThat(result.sources().get(HKLM_64).status()).isEqualTo(ScanStatus.FAILED);
        assertThat(result.changes()).containsOnlyKeys(ProgramChangeStatus.UNKNOWN);
        select();
        complete();
        assertThat(validity("app")).isEqualTo("EVIDENCE_UNVERIFIED");
        assertThat(metadata()).isEqualTo(before);
    }

    @Test
    void 새로_확인한_설치_위치와_겹치는_판단은_파일이_그대로여도_한_번_다시_분석한다() {
        confirmCurrentState();
        judge("app");
        judge("other");
        registry.install(HKLM_64, "app", "App", "1", absolute("app").toUpperCase());

        assertThat(nextRequest().changes()).containsOnlyKeys(ProgramChangeStatus.NEW_OBSERVATION);

        assertThat(select().decisions()).containsEntry(target("app"), TargetSelection.REANALYZE)
                .containsEntry(target("other"), TargetSelection.REUSED);
        complete();
        assertThat(validity("app")).isEqualTo("NEEDS_REVIEW");
        assertThat(validity("other")).isEqualTo("VALID");

        jdbc.update("UPDATE analysis_result SET validity_status = 'VALID'");
        nextRequest();
        assertThat(select().decisions()).as("이미 확인한 설치 정보").containsEntry(target("app"), TargetSelection.REUSED);
    }

    @Test
    void 취소된_요청에는_기록하지_않고_확정_정보도_바꾸지_않는다() {
        confirmWithPrograms();
        var before = confirmedData();
        registry.install(HKLM_64, "new", "New", "1", null);
        collect(0);
        control.requestCancel(request, Instant.now());

        assertThat(collection.collectPrograms(request).cancelled()).isTrue();

        assertThat(observations.findProgramSources(request)).isEmpty();
        finalization.cancel(request);
        assertThat(confirmedData()).isEqualTo(before);
    }

    @Test
    void 선별을_마친_요청에서는_조회할_수_없다() {
        collect(0);
        select();

        assertThatThrownBy(() -> collection.collectPrograms(request)).isInstanceOf(RequestAccessException.class);
    }

    private ProgramCollectionResult nextRequest() {
        collect(0);
        return collection.collectPrograms(request);
    }

    private void confirmWithPrograms() {
        nextRequest();
        select();
        complete();
    }

    private Map<String, Object> metadata() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM program_metadata");
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private long programEvidence() {
        return jdbc.queryForObject("INSERT INTO evidence (type, source, content, source_program_id, collected_at, validity_status)"
                + " SELECT 'INSTALLED_PROGRAM', 's', 'c', id, '2026-12-30T00:00:00Z', 'VALID' FROM program RETURNING id", Long.class);
    }

    private void member(String path) {
        jdbc.update("INSERT INTO program_target SELECT id, ?, 'r', 'VALID' FROM program", target(path));
    }
}
