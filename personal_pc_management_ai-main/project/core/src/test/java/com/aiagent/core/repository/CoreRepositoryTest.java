package com.aiagent.core.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.EvidenceType;
import com.aiagent.core.model.EvidenceValidity;
import com.aiagent.core.model.InstallationStatus;
import com.aiagent.core.model.ProgramChangeStatus;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.RegistrationStatus;
import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetAnalysisStatus;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TargetType;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class CoreRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-30T01:02:03.1234567Z");

    @TempDir
    Path tempDir;

    JdbcTemplate jdbc;
    TestData data;
    TargetRepository targets;
    ProgramRepository programs;
    RequestTargetRepository requestTargets;
    ObservationRepository observations;
    ConfirmedDataRepository confirmed;
    TempEvidenceRepository evidence;
    long request;
    long otherRequest;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(TestDatabase.create(tempDir.resolve("test.db")));
        data = new TestData(jdbc);
        targets = new TargetRepository(jdbc);
        programs = new ProgramRepository(jdbc);
        requestTargets = new RequestTargetRepository(jdbc);
        observations = new ObservationRepository(jdbc, programs);
        confirmed = new ConfirmedDataRepository(jdbc);
        evidence = new TempEvidenceRepository(jdbc, programs, confirmed);
        request = data.request();
        otherRequest = data.request();
    }

    @Test
    void 임시_대상을_등록하면_ID가_발급되고_그대로_조회된다() {
        long parent = targets.insertProvisional(request, null, "C:", TargetType.DIRECTORY, "C:\\");
        long child = targets.insertProvisional(request, parent, "it's", TargetType.FILE, "C:\\it's; DROP TABLE target;--");
        requestTargets.add(request, child, RequestScope.INITIAL);

        assertThat(child).isGreaterThan(parent);
        assertThat(targets.findInRequest(request, child)).contains(new Target(child, parent, "it's", TargetType.FILE,
                RegistrationStatus.PROVISIONAL, request, "C:\\it's; DROP TABLE target;--", null));
        assertThat(targets.findProvisionalByPath(request, "C:\\").orElseThrow().parentId()).isNull();
    }

    @Test
    void 다른_요청의_대상에는_접근할_수_없다() {
        long shared = data.confirmedTarget();
        long foreign = data.provisionalTarget(otherRequest);
        data.allow(otherRequest, shared, foreign);

        assertThat(targets.findInRequest(request, shared)).isEmpty();
        assertThat(targets.findInRequest(request, foreign)).isEmpty();
        assertThatThrownBy(() -> requestTargets.requireAllowed(request, shared))
                .isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> requestTargets.add(request, foreign, RequestScope.APPROVED_EXPANSION))
                .isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> targets.insertProvisional(request, foreign, "x", TargetType.FILE, "C:\\x"))
                .isInstanceOf(RequestAccessException.class);

        requestTargets.add(request, shared, RequestScope.APPROVED_EXPANSION);
        assertThat(targets.findInRequest(request, shared)).isPresent();
    }

    @Test
    void 다른_요청의_임시_프로그램에는_접근할_수_없다() {
        long foreign = data.provisionalProgram(otherRequest);
        long own = programs.insertProvisional(request, "p");
        long common = data.confirmedProgram();

        assertThat(programs.findVisible(request, foreign)).isEmpty();
        assertThat(programs.findVisibleByName(request, "p")).extracting("id").containsExactly(own, common);
        assertThatThrownBy(() -> observations.saveProgram(new ProgramObservation(request, foreign, null, null,
                InstallationStatus.UNKNOWN, null, null, ProgramChangeStatus.UNKNOWN))).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> evidence.insert(evidenceFrom(foreign, null, null)))
                .isInstanceOf(RequestAccessException.class);
    }

    @Test
    void 확정_데이터는_요청에_허용된_대상만_조회된다() {
        long mine = data.confirmedTarget();
        long hidden = data.confirmedTarget();
        data.allow(request, mine);
        data.allow(otherRequest, hidden);
        for (long target : List.of(mine, hidden)) {
            jdbc.update("INSERT INTO target_metadata VALUES (?, NULL, 'GENERAL', '2026-12-30T00:00:00Z', 0, NULL, NULL, 0, NULL, 'COMPLETE')", target);
            jdbc.update("INSERT INTO analysis_result (target_id, purpose, decision_status, confirmed_facts, inference,"
                    + " analysis_scope, analyzed_at, validity_status) VALUES (?, 'p', 'ON_HOLD', 'f', 'i', 's', '2026-12-30T00:00:00Z', 'VALID')", target);
        }
        long visibleRelationship = data.confirmedRelationship(mine);
        long hiddenRelationship = data.confirmedRelationship(hidden);
        long visibleEvidence = data.confirmedEvidence(mine);
        long hiddenEvidence = data.confirmedEvidence(hidden);

        assertThat(confirmed.findResult(request, mine).orElseThrow().estimatedReclaimableBytes()).isNull();
        assertThat(confirmed.findTargetMetadata(request, mine).orElseThrow().sizeBytes()).isZero();
        assertThat(confirmed.findResult(request, hidden)).isEmpty();
        assertThat(confirmed.findTargetMetadata(request, hidden)).isEmpty();
        assertThat(confirmed.findRelationships(request, 10, 0)).extracting("id").containsExactly(visibleRelationship);
        confirmed.requireEvidenceVisible(request, visibleEvidence);
        assertThatThrownBy(() -> confirmed.requireEvidenceVisible(request, hiddenEvidence))
                .isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> evidence.insert(evidenceFrom(null, null, hiddenRelationship)))
                .isInstanceOf(RequestAccessException.class);
    }

    @Test
    void 미확인_용량은_NULL이며_0과_구분된다() {
        long unknown = allowedTarget();
        long empty = allowedTarget();
        observations.saveTarget(observation(unknown, ProtectionStatus.GENERAL, CoverageStatus.UNEXPECTED_MISSING, null));
        observations.saveTarget(observation(empty, ProtectionStatus.GENERAL, CoverageStatus.COMPLETE, 0L));

        TargetObservation unknownResult = observations.findTarget(request, unknown).orElseThrow();
        assertThat(unknownResult.sizeBytes()).isNull();
        assertThat(unknownResult.modifiedAt()).isNull();
        assertThat(unknownResult.collectedAt()).isEqualTo(NOW);
        assertThat(unknownResult.isSizeComplete()).isFalse();
        assertThat(unknownResult.isSizePartial()).isFalse();
        TargetObservation emptyResult = observations.findTarget(request, empty).orElseThrow();
        assertThat(emptyResult.sizeBytes()).isZero();
        assertThat(emptyResult.isSizeComplete()).isTrue();
    }

    @Test
    void 보호_폴더의_용량을_저장하고_부분과_전체를_구분한다() {
        long full = allowedTarget();
        long partial = allowedTarget();
        long unknown = allowedTarget();
        observations.saveTarget(observation(full, ProtectionStatus.PROTECTED, CoverageStatus.COMPLETE, 100L));
        observations.saveTarget(observation(partial, ProtectionStatus.PROTECTED, CoverageStatus.PROTECTED_EXCLUDED, 40L));
        observations.saveTarget(observation(unknown, ProtectionStatus.PROTECTED, CoverageStatus.PROTECTED_EXCLUDED, null));

        assertThat(observations.findTarget(request, full).orElseThrow().isSizeComplete()).isTrue();
        TargetObservation partialResult = observations.findTarget(request, partial).orElseThrow();
        assertThat(partialResult.sizeBytes()).isEqualTo(40);
        assertThat(partialResult.isSizePartial()).isTrue();
        assertThat(partialResult.isSizeComplete()).isFalse();
        TargetObservation unknownResult = observations.findTarget(request, unknown).orElseThrow();
        assertThat(unknownResult.sizeBytes()).isNull();
        assertThat(unknownResult.isSizePartial()).isFalse();
    }

    @Test
    void 관찰값을_다시_저장하면_이전_값을_대체한다() {
        long target = allowedTarget();
        observations.saveTarget(observation(target, ProtectionStatus.GENERAL, CoverageStatus.COMPLETE, 5L));
        observations.saveTarget(observation(target, ProtectionStatus.GENERAL, CoverageStatus.UNEXPECTED_MISSING, null));

        assertThat(observations.findTarget(request, target).orElseThrow())
                .isEqualTo(observation(target, ProtectionStatus.GENERAL, CoverageStatus.UNEXPECTED_MISSING, null));

        long program = programs.insertProvisional(request, "p");
        ProgramObservation installed = new ProgramObservation(request, program, null, "C:\\App",
                InstallationStatus.INSTALLED, NOW, "HKLM_64\\APP", ProgramChangeStatus.NEW_OBSERVATION);
        observations.saveProgram(new ProgramObservation(request, program, "1", null, InstallationStatus.UNKNOWN, null, null,
                ProgramChangeStatus.UNKNOWN));
        observations.saveProgram(installed);
        assertThat(observations.findProgram(request, program)).contains(installed);
        assertThat(observations.findProgram(otherRequest, program)).isEmpty();
    }

    @Test
    void 하위_대상은_용량이_큰_순서이고_미확인은_마지막이다() {
        long parent = targets.insertProvisional(request, null, "root", TargetType.DIRECTORY, "C:\\root");
        Long[] sizes = {10L, null, 30L, 0L};
        for (int i = 0; i < sizes.length; i++) {
            long child = targets.insertProvisional(request, parent, "c" + i, TargetType.DIRECTORY, "C:\\root\\c" + i);
            requestTargets.add(request, child, RequestScope.INITIAL);
            observations.saveTarget(observation(child, ProtectionStatus.GENERAL,
                    sizes[i] == null ? CoverageStatus.UNEXPECTED_MISSING : CoverageStatus.COMPLETE, sizes[i]));
        }

        assertThat(targets.findChildrenInRequest(request, parent, 10, 0)).extracting(Target::name)
                .containsExactly("c2", "c0", "c3", "c1");
        assertThat(targets.findChildrenInRequest(request, parent, 2, 2)).extracting(Target::name)
                .containsExactly("c3", "c1");
        assertThat(targets.findChildrenInRequest(otherRequest, parent, 10, 0)).isEmpty();
    }

    @Test
    void 임시_근거는_해당_요청에서만_사용할_수_있다() {
        long target = allowedTarget();
        long id = evidence.insert(evidenceFrom(null, target, null));

        TempEvidence saved = evidence.find(request, id).orElseThrow();
        assertThat(saved.sourceTargetId()).isEqualTo(target);
        assertThat(saved.sourceProgramId()).isNull();
        assertThat(saved.contentHash()).isEqualTo("content");
        assertThat(List.of(saved.sourceMetadataHash(), saved.sourceDirectHash(), saved.sourceCoverageHash()))
                .as("내용 지문과 별개인 출처 지문").containsExactly("tree", "direct", "coverage");
        assertThat(saved.validityStatus()).isEqualTo(EvidenceValidity.VALID);
        assertThat(saved.collectedAt()).isEqualTo(NOW);
        assertThat(evidence.find(otherRequest, id)).isEmpty();
        assertThat(evidence.findAll(otherRequest, 10, 0)).isEmpty();

        long notAllowed = data.confirmedTarget();
        assertThatThrownBy(() -> evidence.insert(evidenceFrom(null, notAllowed, null)))
                .hasStackTraceContaining("FOREIGN KEY constraint failed");
    }

    @Test
    void 분석_상태는_해당_요청에서만_변경된다() {
        long target = allowedTarget();

        assertThat(requestTargets.updateAnalysisStatus(otherRequest, target, TargetAnalysisStatus.COMPLETED, null)).isFalse();
        assertThat(requestTargets.updateAnalysisStatus(request, target, TargetAnalysisStatus.NOT_ANALYZED, "한도 도달")).isTrue();
        assertThat(requestTargets.updateReanalysisRequired(request, target, true)).isTrue();

        assertThat(requestTargets.find(request, target)).hasValueSatisfying(saved -> {
            assertThat(saved.analysisStatus()).isEqualTo(TargetAnalysisStatus.NOT_ANALYZED);
            assertThat(saved.failureReason()).isEqualTo("한도 도달");
            assertThat(saved.reanalysisRequired()).isTrue();
        });
    }

    private long allowedTarget() {
        long target = data.confirmedTarget();
        data.allow(request, target);
        return target;
    }

    private TargetObservation observation(long target, ProtectionStatus protection, CoverageStatus coverage, Long size) {
        ScanStatus scan = coverage == CoverageStatus.UNEXPECTED_MISSING ? ScanStatus.FAILED : ScanStatus.SUCCESS;
        return new TargetObservation(request, target, null, protection, NOW, coverage, 0, null, null, size, null,
                scan, ChangeStatus.UNKNOWN, 0, false, "v");
    }

    private TempEvidence evidenceFrom(Long program, Long target, Long relationship) {
        EvidenceType type = relationship == null ? EvidenceType.METADATA : EvidenceType.RELATIONSHIP;
        return new TempEvidence(null, request, type, "s", "c", program, "content", NOW, target, relationship, null,
                "tree", "direct", "coverage", null);
    }
}
