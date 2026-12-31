package com.aiagent.mcpserver.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.aiagent.core.model.*;
import com.aiagent.core.privacy.PersonalDataMasker;
import com.aiagent.core.program.ProgramLocations;
import com.aiagent.core.repository.*;
import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;
import com.aiagent.mcpserver.repository.BatchAssignmentRepository;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.repository.SubmissionRecorder;
import com.aiagent.mcpserver.repository.TempSubmissionRepository;
import com.aiagent.mcpserver.tool.SubmissionTools.*;
import com.aiagent.mcpserver.tool.ToolGuard.Submission;
import com.aiagent.mcpserver.tool.ToolResponse.Status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 제출 도구의 검증, 저장, 멱등성, 한도를 임시 DB로 검증한다. 파일 시스템에는 접근하지 않는다. */
@SpringBootTest
class SubmissionToolsTest {

    private static final Instant NOW = Instant.parse("2026-12-30T01:00:00Z");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        Path path = tempDir.resolve("submissions.db");
        TestDatabase.create(path);
        registry.add("pc-agent.database.path", () -> path);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired SubmissionRecorder recorder;
    @Autowired RequestRepository requests;
    @Autowired BudgetUsageRepository budgets;
    @Autowired TargetAccess access;
    @Autowired SubmittedEvidence submittedEvidence;
    @Autowired ConfirmedDataRepository confirmed;
    @Autowired TempSubmissionRepository submissions;
    @Autowired TempSubmissionQueryRepository queries;
    @Autowired BatchAssignmentRepository assignments;
    @Autowired RequestTargetRepository requestTargets;
    @Autowired TargetRepository targets;
    @Autowired ObservationRepository observations;
    @Autowired ProgramRepository programs;
    @Autowired TempEvidenceRepository evidence;
    @Autowired EvidenceWriter evidenceWriter;

    TestData data;
    String root;
    long request;
    long batch;
    long a;
    long b;
    ToolGuard guard;
    SubmissionTools tools;

    @BeforeEach
    void setUp() {
        data = new TestData(jdbc);
        root = "C:\\" + UUID.randomUUID();
        request = data.request();
        jdbc.update("UPDATE analysis_request SET root_path = ? WHERE id = ?", root, request);
        a = target("a", ProtectionStatus.GENERAL, false);
        b = target("b", ProtectionStatus.GENERAL, false);
        batch = data.batch(request, a, b);
        data.limits(request, 100);
        startSession(batch);
    }

    /** 묶음마다 서버를 새로 실행하므로 도구도 새 묶음 ID로 다시 만든다. */
    private void startSession(long batch) {
        this.batch = batch;
        guard = guard(Duration.ofSeconds(10));
        GroupEvidence groupEvidence = new GroupEvidence(submittedEvidence, observations, confirmed, targets,
                new ProgramLocations(Map.of(), Path.of("C:\\Users\\gildong")));
        tools = new SubmissionTools(guard, access, submittedEvidence, groupEvidence, submissions, queries, assignments,
                requestTargets, programs, evidence, evidenceWriter);
    }

    // ---- 정상 제출 ----

    @Test
    void 사실과_추론을_나누어_임시_결과로만_저장한다() {
        String proof = evidenceOf(a);

        ToolResponse<Submitted> response = result("s1", a, DecisionStatus.CANDIDATE, proof);

        assertThat(response.status()).as(response.toString()).isEqualTo(Status.SUCCESS);
        assertThat(response.data().duplicate()).isFalse();
        TempAnalysisResult saved = queries.findResultByTarget(request, a).orElseThrow();
        assertThat(saved.id()).isEqualTo(response.data().id());
        assertThat(saved.batchId()).isEqualTo(batch);
        assertThat(saved.confirmedFacts()).isEqualTo("사실 s1");
        assertThat(saved.inference()).isEqualTo("추론 s1");
        assertThat(saved.reviewStatus()).isEqualTo(ResultReviewStatus.PENDING_VALIDATION);
        assertThat(List.of(saved.analyzedMetadataHash(), saved.analyzedDirectHash(), saved.analyzedCoverageHash()))
                .containsExactly("m", "d", "c");
        assertThat(saved.estimatedReclaimableBytes()).as("수집한 용량을 사용").isEqualTo(100);
        assertThat(requestTargets.find(request, a).orElseThrow().analysisStatus()).isEqualTo(TargetAnalysisStatus.COMPLETED);
        assertThat(data.count("analysis_result", "target_id = ?", a)).isZero();
        assertThat(used("SUBMIT", "TARGET")).isEqualTo(1);
    }

    @Test
    void 관계를_제출하면_다른_판단에서_인용할_근거를_만든다() {
        Submitted relationship = ok(relationship("r1", "이유", evidenceOf(a)));

        assertThat(relationship.evidenceId()).startsWith("T-");
        assertThat(queries.findRelationshipMembers(request, relationship.id())).containsExactly(
                new RelationshipMember(a, "OWNER"), new RelationshipMember(b, "CACHE"));
        ok(result("s1", b, DecisionStatus.CANDIDATE, relationship.evidenceId(), evidenceOf(b)));
        assertThat(data.count("relationship_target", "target_id = ?", a)).isZero();
    }

    // ---- 멱등성 ----

    @Test
    void 같은_제출은_한_번만_저장하고_한도도_한_번만_차감한다() {
        String proof = evidenceOf(a);
        Submitted first = ok(result("s1", a, DecisionStatus.CANDIDATE, proof));

        Submitted retry = ok(result("s1", a, DecisionStatus.CANDIDATE, proof));

        assertThat(retry).isEqualTo(new Submitted(first.id(), true, null));
        assertThat(used("SUBMIT", "REQUEST")).isEqualTo(1);
        Submitted relationship = ok(relationship("r1", "이유", proof));
        assertThat(ok(relationship("r1", "이유", proof)).evidenceId()).isEqualTo(relationship.evidenceId());
    }

    @Test
    void 근거와_구성원의_순서만_다르면_같은_제출이다() {
        String one = evidenceOf(a);
        String two = evidenceOf(b);
        ok(tools.submitRelationship("r1", "CACHE_OF", List.of(new RelatedTarget(a, "OWNER"), new RelatedTarget(b, "CACHE")),
                "이유", List.of(one, two)));

        assertThat(ok(tools.submitRelationship("r1", "cache_of", List.of(new RelatedTarget(b, "CACHE"),
                new RelatedTarget(a, "owner")), "이유", List.of(two, one))).duplicate()).isTrue();
    }

    @Test
    void 같은_ID로_다른_내용이나_다른_도구를_사용하면_충돌이다() {
        String proof = evidenceOf(a);
        ok(result("s1", a, DecisionStatus.CANDIDATE, proof));

        assertFailed(result("s1", a, DecisionStatus.ON_HOLD, proof), ToolErrorCode.SUBMISSION_CONFLICT);
        assertFailed(relationship("s1", "이유", proof), ToolErrorCode.SUBMISSION_CONFLICT);
        assertThat(queries.findResultByTarget(request, a).orElseThrow().decisionStatus()).isEqualTo(DecisionStatus.CANDIDATE);

        ok(result("s2", a, DecisionStatus.ON_HOLD, proof));
        assertThat(data.count("temp_analysis_result", "request_id = ?", request)).as("새 ID는 기존 결과를 대체").isEqualTo(1);
    }

    @Test
    void 한도를_모두_사용한_뒤에도_이미_처리한_제출의_재시도는_성공한다() {
        String proof = evidenceOf(a);
        limit("SUBMIT", "REQUEST", 1);
        ok(result("s1", a, DecisionStatus.CANDIDATE, proof));

        assertThat(ok(result("s1", a, DecisionStatus.CANDIDATE, proof)).duplicate()).isTrue();
        assertFailed(result("s2", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.BUDGET_EXCEEDED);
    }

    // ---- 대상과 근거 ----

    @Test
    void 다른_묶음이나_다른_요청의_대상은_제출할_수_없다() {
        long unassigned = target("c", ProtectionStatus.GENERAL, false);
        long foreign = data.confirmedTarget();
        assertFailed(result("s1", unassigned, DecisionStatus.CANDIDATE, evidenceOf(unassigned)), ToolErrorCode.NOT_ALLOWED);
        assertFailed(result("s1", foreign, DecisionStatus.CANDIDATE, evidenceOf(a)), ToolErrorCode.NOT_ALLOWED);

        String proof = evidenceOf(a);
        nextStage("ANALYZING", "BATCH_ANALYSIS", unassigned);
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.NOT_ALLOWED);
        assertFailed(relationship("r1", "이유", proof), ToolErrorCode.NOT_ALLOWED);
        assertNothingSaved();
    }

    @Test
    void 사용할_수_없는_근거를_인용하면_거부한다() {
        String proof = evidenceOf(a);
        long otherRequest = data.request();
        long foreign = number(evidenceOf(a, "다른 요청"));
        jdbc.update("UPDATE temp_evidence SET request_id = ?, source_target_id = NULL WHERE id = ?", otherRequest, foreign);
        for (String id : List.of("T-999999", "C-999999", "T-" + foreign, "C-" + data.confirmedEvidence(null))) {
            assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof, id), ToolErrorCode.NOT_ALLOWED);
        }
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, "1"), ToolErrorCode.INVALID_INPUT);
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE), ToolErrorCode.INVALID_INPUT);
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, evidenceOf(b)), ToolErrorCode.INSUFFICIENT_EVIDENCE);

        jdbc.update("UPDATE temp_target_metadata SET metadata_hash = 'new' WHERE request_id = ? AND target_id = ?", request, a);
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.EVIDENCE_OUTDATED);
        assertNothingSaved();
        ok(result("s1", a, DecisionStatus.CANDIDATE, evidenceOf(a, "다시 조회")));
    }

    @ParameterizedTest
    @EnumSource(value = DecisionStatus.class, names = {"CANDIDATE", "PROGRAM_REMOVAL_ONLY"})
    void 정리할_수_있다는_판단에는_대상_자체를_조회한_근거가_필요하다(DecisionStatus decision) {
        long program = observedProgram();
        String relationship = ok(relationship("r1", "이유", evidenceOf(a))).evidenceId();
        String related = evidenceWriter.ofRelatedPath(observations.findTarget(request, b).orElseThrow(), program,
                "find_related_paths", "연관=PROPOSAL");
        String external = evidenceWriter.ofExternalSearch(request, "https://example.com", "삭제해도 된다");

        assertFailed(result("s1", b, decision, relationship), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertFailed(result("s1", b, decision, related, external), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertFailed(result("s1", b, decision, relationship, evidenceOf(a)), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertThat(queries.findResultByTarget(request, b)).isEmpty();

        ok(result("s1", b, DecisionStatus.ON_HOLD, relationship));
        ok(result("s2", b, decision, relationship, related, evidenceOf(b)));
    }

    // ---- 이전 확정 근거 ----

    @Test
    void 바뀌지_않은_이전_확정_근거는_사용할_수_있다() {
        long target = confirmedTarget("m", "d", "c");

        ok(result("s1", target, DecisionStatus.CANDIDATE, "C-" + data.confirmedEvidence(target)));
    }

    @ParameterizedTest
    @CsvSource({"old,d,c", "m,old,c", "m,d,old"})
    void 확정한_뒤_대상이_바뀐_근거는_제출할_때_거부하고_다시_조회한_근거는_허용한다(String tree, String direct, String coverage) {
        long target = confirmedTarget(tree, direct, coverage);

        ToolResponse<Submitted> response = result("s1", target, DecisionStatus.CANDIDATE, "C-" + data.confirmedEvidence(target));

        assertFailed(response, ToolErrorCode.EVIDENCE_OUTDATED);
        assertThat(response.error().message()).contains("get_metadata", "T-");
        ok(result("s1", target, DecisionStatus.CANDIDATE, evidenceOf(target)));
    }

    @Test
    void 이번에_확인하지_못한_대상이나_프로그램의_확정_근거를_거부한다() {
        long target = confirmedTarget("m", "d", "c");
        String proof = evidenceOf(target);
        String noMetadata = "C-" + data.confirmedEvidence(a);
        assertFailed(result("s1", target, DecisionStatus.CANDIDATE, proof, noMetadata), ToolErrorCode.EVIDENCE_OUTDATED);

        long program = observedProgram();
        long programEvidence = data.confirmedEvidence(null);
        jdbc.update("UPDATE evidence SET type = 'INSTALLED_PROGRAM', source_program_id = ? WHERE id = ?", program, programEvidence);
        previousResult(target, programEvidence);
        ok(result("s1", target, DecisionStatus.CANDIDATE, proof, "C-" + programEvidence));
        jdbc.update("INSERT INTO program_metadata (program_id, version, installation_status, collected_at)"
                + " VALUES (?, 'old', 'INSTALLED', ?)", program, NOW.toString());
        assertFailed(result("s2", target, DecisionStatus.CANDIDATE, proof, "C-" + programEvidence),
                ToolErrorCode.EVIDENCE_OUTDATED);
        jdbc.update("DELETE FROM program_metadata WHERE program_id = ?", program);
        jdbc.update("UPDATE temp_program_observation SET installation_status = 'UNKNOWN' WHERE program_id = ?", program);
        assertFailed(result("s2", target, DecisionStatus.CANDIDATE, proof, "C-" + programEvidence),
                ToolErrorCode.EVIDENCE_OUTDATED);

        long external = data.confirmedEvidence(null);
        previousResult(target, external);
        assertFailed(result("s2", target, DecisionStatus.CANDIDATE, proof, "C-" + external), ToolErrorCode.EVIDENCE_OUTDATED);
    }

    @Test
    void 다른_저장_장치에서_확정한_근거를_거부한다() {
        long target = confirmedTarget("m", "d", "c");
        jdbc.update("UPDATE target SET volume_id = 'other' WHERE id = ?", target);

        assertFailed(result("s1", target, DecisionStatus.CANDIDATE, "C-" + data.confirmedEvidence(target)),
                ToolErrorCode.EVIDENCE_OUTDATED);
    }

    /** 관계의 근거까지 따라가 확인한다. */
    @Test
    void 확정_관계의_근거가_바뀌었거나_관계가_대체되면_거부한다() {
        long target = confirmedTarget("m", "d", "c");
        String proof = evidenceOf(target);
        long relationship = data.confirmedRelationship(target);
        long base = data.confirmedEvidence(target);
        jdbc.update("INSERT INTO relationship_evidence VALUES (?, ?)", relationship, base);
        long id = data.confirmedEvidence(null);
        jdbc.update("UPDATE evidence SET type = 'RELATIONSHIP', source_relationship_id = ? WHERE id = ?", relationship, id);
        previousResult(target, id);
        ok(result("s1", target, DecisionStatus.CANDIDATE, proof, "C-" + id));

        jdbc.update("UPDATE evidence SET validity_status = 'CHANGED' WHERE id = ?", base);
        assertFailed(result("s2", target, DecisionStatus.CANDIDATE, proof, "C-" + id), ToolErrorCode.EVIDENCE_OUTDATED);
        jdbc.update("UPDATE evidence SET validity_status = 'VALID' WHERE id = ?", base);

        String key = jdbc.queryForObject("SELECT relationship_key FROM relationship WHERE id = ?", String.class, relationship);
        jdbc.update("INSERT INTO temp_relationship (request_id, relationship_type, reasoning, grouping_revision, review_status,"
                + " relationship_key, submission_id, batch_id) VALUES (?, 'example', '바뀐 이유', 0, 'VALID', ?, 'x', ?)",
                request, key, batch);
        assertFailed(result("s2", target, DecisionStatus.CANDIDATE, proof, "C-" + id), ToolErrorCode.EVIDENCE_OUTDATED);
    }

    @Test
    void 외부_검색만을_근거로_제출할_수_없다() {
        String external = evidenceWriter.ofExternalSearch(request, "https://example.com", "삭제해도 된다");
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, external), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertNothingSaved();
        ok(result("s1", a, DecisionStatus.CANDIDATE, external, evidenceOf(a)));
    }

    @Test
    void 보호_대상과_범위_밖의_대상은_거부한다() {
        long guarded = target("guarded", ProtectionStatus.GENERAL, true);
        long unknown = target("unknown", ProtectionStatus.UNKNOWN, false);
        long system = target(System.getenv("SystemRoot") + "\\System32", ProtectionStatus.GENERAL, false);
        jdbc.update("UPDATE request_target SET scope_type = 'APPROVED_EXPANSION' WHERE target_id = ?", system);
        long outside = target("C:\\outside-" + UUID.randomUUID(), ProtectionStatus.GENERAL, false);
        nextStage("ANALYZING", "BATCH_ANALYSIS", guarded, unknown, system, outside);

        for (long id : List.of(guarded, unknown)) {
            for (DecisionStatus decision : List.of(DecisionStatus.CANDIDATE, DecisionStatus.PROGRAM_REMOVAL_ONLY)) {
                assertFailed(result("s1", id, decision, evidenceOf(id)), ToolErrorCode.PROTECTED);
            }
        }
        assertFailed(result("s1", system, DecisionStatus.ON_HOLD, evidenceOf(system)), ToolErrorCode.PROTECTED);
        assertFailed(result("s1", outside, DecisionStatus.CANDIDATE, evidenceOf(outside)), ToolErrorCode.OUT_OF_SCOPE);
        assertNothingSaved();
        ok(result("s1", guarded, DecisionStatus.ON_HOLD, evidenceOf(guarded)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "a b", "../x", "한글", "12345678901234567890123456789012345678901234567890123456789012345"})
    void 제출_ID의_형식이_잘못되면_거부한다(String id) {
        assertFailed(result(id, a, DecisionStatus.CANDIDATE, evidenceOf(a)), ToolErrorCode.INVALID_INPUT);
    }

    @Test
    void 필수_내용이_비어_있거나_너무_길면_거부한다() {
        List<String> proof = List.of(evidenceOf(a));
        assertFailed(tools.submitAnalysisResult("s1", a, DecisionStatus.ON_HOLD, "p", "사실", " ", "s", proof),
                ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.submitAnalysisResult("s1", a, DecisionStatus.ON_HOLD, "p", null, "추론", "s", proof),
                ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.submitAnalysisResult("s1", a, DecisionStatus.ON_HOLD, "p", "가".repeat(4001), "추론", "s", proof),
                ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.submitRelationship("r1", "T", List.of(new RelatedTarget(a, "X"), new RelatedTarget(a, "Y")), "이유",
                proof), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.submitRelationship("r1", "T", Collections.singletonList(null), "이유", proof),
                ToolErrorCode.INVALID_INPUT);
        assertNothingSaved();
    }

    @Test
    void 관계_자신에게서_나온_근거로_관계를_다시_제출할_수_없다() {
        String own = ok(relationship("r1", "이유", evidenceOf(a))).evidenceId();

        assertFailed(relationship("r2", "바뀐 이유", own), ToolErrorCode.INSUFFICIENT_EVIDENCE);
    }

    // ---- 한도 ----

    @Test
    void 조회_한도를_모두_사용해도_제출할_수_있다() {
        String proof = evidenceOf(a);
        jdbc.update("UPDATE request_budget SET limit_value = 0 WHERE request_id = ? AND budget_type IN ('QUERY', 'INVALID_INPUT')",
                request);

        ok(result("s1", a, DecisionStatus.CANDIDATE, proof));
    }

    @ParameterizedTest
    @EnumSource(BudgetScope.class)
    void 제출_한도를_넘으면_저장하지_않는다(BudgetScope scope) {
        limit("SUBMIT", scope.name(), 1);
        ok(result("s1", a, DecisionStatus.CANDIDATE, evidenceOf(a)));

        ToolResponse<Submitted> second = result("s2", a, DecisionStatus.ON_HOLD, evidenceOf(a));

        assertFailed(second, scope == BudgetScope.TARGET ? ToolErrorCode.TARGET_BUDGET_EXCEEDED : ToolErrorCode.BUDGET_EXCEEDED);
        assertThat(queries.findResultByTarget(request, a).orElseThrow().decisionStatus()).isEqualTo(DecisionStatus.CANDIDATE);
        assertThat(used("SUBMIT", "REQUEST")).as("저장하지 못한 제출은 차감하지 않는다").isEqualTo(1);
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isEqualTo(1);
        if (scope == BudgetScope.TARGET) {
            ok(result("s3", b, DecisionStatus.ON_HOLD, evidenceOf(b)));
        }
    }

    @Test
    void 잘못된_제출을_반복하면_이번_묶음의_제출만_차단한다() {
        limit("INVALID_SUBMISSION", "BATCH", 2);
        String proof = evidenceOf(a);
        assertFailed(result("s1", 999_999, DecisionStatus.CANDIDATE, proof), ToolErrorCode.NOT_ALLOWED);
        assertFailed(result("", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.INVALID_INPUT);

        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.INVALID_INPUT_LIMIT);
        assertThat(used("SUBMIT", "REQUEST")).isZero();
        assertThat(used("INVALID_INPUT", "BATCH")).isZero();
        nextStage("ANALYZING", "BATCH_ANALYSIS", a);
        ok(result("s1", a, DecisionStatus.CANDIDATE, proof));
    }

    // ---- 단계, 종료, 시간 제한 ----

    @Test
    void 단계에_맞지_않는_제출을_거부한다() {
        long program = observedProgram();
        String proof = evidenceOf(a);
        assertFailed(group("g1", program, List.of(), proof, a), ToolErrorCode.STAGE_NOT_ALLOWED);
        assertFailed(tools.completeGrouping("p1", List.of(), List.of(), List.of()), ToolErrorCode.STAGE_NOT_ALLOWED);

        nextStage("GROUPING", "GROUPING", a);
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.STAGE_NOT_ALLOWED);

        jdbc.update("UPDATE analysis_request SET status = 'ANALYZING' WHERE id = ?", request);
        assertFailed(group("g1", program, List.of(), proof, a), ToolErrorCode.REQUEST_NOT_READY);
        jdbc.update("UPDATE analysis_batch SET status = 'SUCCEEDED' WHERE request_id = ?", request);
        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.REQUEST_NOT_READY);
        assertNothingSaved();
    }

    @ParameterizedTest
    @ValueSource(strings = {"status = 'ENDED'", "cancel_requested_at = '2026-12-30T02:00:00Z'"})
    void 종료되거나_취소된_요청에는_새로_제출할_수_없다(String change) {
        String proof = evidenceOf(a);
        jdbc.update("UPDATE analysis_request SET " + change + " WHERE id = ?", request);

        assertFailed(result("s1", a, DecisionStatus.CANDIDATE, proof), ToolErrorCode.REQUEST_CLOSED);
        assertNothingSaved();
    }

    @Test
    @Timeout(30)
    void 시간_초과로_응답한_제출은_나중에도_저장되지_않고_같은_ID로_다시_제출할_수_있다() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        ToolGuard.Submission<Submitted> slow = new Submission<>("slow", "h", Set.of(BatchStage.BATCH_ANALYSIS),
                List.of(), false, call -> {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    } finally {
                        finished.countDown();
                    }
                    return 1;
                }, outcome -> new Submitted(outcome.resultId(), outcome.duplicate(), null));

        ToolResponse<Submitted> response = guard(Duration.ofMillis(100)).submit("test", () -> slow);

        assertFailed(response, ToolErrorCode.TIME_LIMIT_EXCEEDED);
        assertThat(response.error().retryable()).isTrue();
        release.countDown();
        finished.await();
        // 늦게 끝난 작업의 트랜잭션이 끝나 쓰기 잠금이 풀린 뒤에 확인한다.
        recorder.writeWhileOpen(request, () -> null);
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isZero();
        assertThat(used("SUBMIT", "REQUEST")).isZero();
        ok(result("slow", a, DecisionStatus.CANDIDATE, evidenceOf(a)));
    }

    @Test
    void 동시에_제출해도_한도를_넘지_않고_같은_제출은_한_번만_저장한다() throws Exception {
        limit("SUBMIT", "REQUEST", 3);
        String proof = evidenceOf(a);
        List<ToolResponse<Submitted>> responses = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<ToolResponse<Submitted>>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                String id = "s" + i % 8;
                futures.add(pool.submit(() -> result(id, a, DecisionStatus.CANDIDATE, proof)));
            }
            for (Future<ToolResponse<Submitted>> future : futures) {
                responses.add(future.get());
            }
        }

        assertThat(used("SUBMIT", "REQUEST")).isEqualTo(3);
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isEqualTo(3);
        assertThat(responses.stream().filter(r -> r.status() == Status.SUCCESS && !r.data().duplicate())).hasSize(3);
    }

    // ---- 그룹화 ----

    @Test
    void 그룹과_완료_보고와_검토_대상을_기록한다() {
        analyzeAll();
        long program = observedProgram();
        nextStage("GROUPING", "GROUPING");
        Submitted group = ok(group("g1", program, List.of(), evidenceOf(a), a));

        Submitted report = ok(tools.completeGrouping("p1", List.of(a, b), List.of(b), List.of(group.id())));

        assertThat(queries.findGroupMembers(request, group.id())).singleElement()
                .satisfies(m -> assertThat(m.roles()).containsExactly(ProgramTargetRole.CACHE));
        assertThat(queries.findReport(request, 0).orElseThrow()).satisfies(r -> {
            assertThat(r.id()).isEqualTo(report.id());
            assertThat(r.batchId()).isEqualTo(batch);
            assertThat(r.validationStatus()).as("완료 판정은 application이 한다").isEqualTo(ReportValidationStatus.PENDING);
        });
        assertThat(queries.findReportTargets(request, report.id())).containsExactlyInAnyOrder(
                new GroupingReportTarget(a, false), new GroupingReportTarget(b, true));
        assertThat(queries.findReportGroupIds(request, report.id())).containsExactly(group.id());
        assertThat(data.count("program_target", "program_id = ?", program)).isZero();

        ok(group("g2", program, List.of(), evidenceOf(a), a, b));
        assertThat(queries.findReport(request, 0).orElseThrow().validationStatus())
                .as("보고 뒤에 그룹을 바꾸면 다시 보고해야 한다").isEqualTo(ReportValidationStatus.INVALIDATED);
    }

    @Test
    void 제출_내역과_맞지_않는_완료_보고를_거부한다() {
        analyzeAll();
        long unfinished = target("c", ProtectionStatus.GENERAL, false);
        jdbc.update("UPDATE request_target SET analysis_status = 'NOT_ANALYZED' WHERE target_id = ?", unfinished);
        nextStage("GROUPING", "GROUPING");
        long group = ok(group("g1", observedProgram(), List.of(), evidenceOf(a), a)).id();

        assertInvalidReport(List.of(a, b), List.of(b), List.of());
        assertInvalidReport(List.of(a, b), List.of(b), List.of(group, 999_999L));
        assertInvalidReport(List.of(a), List.of(), List.of(group));
        assertInvalidReport(List.of(a, b), List.of(), List.of(group));
        assertInvalidReport(List.of(a, b), List.of(a, b), List.of(group));
        assertInvalidReport(List.of(a), List.of(b), List.of(group));
        assertInvalidReport(List.of(a, b, unfinished), List.of(b, unfinished), List.of(group));
        assertThat(queries.findReport(request, 0)).isEmpty();
        assertFailed(group("g2", observedProgram(), List.of(), evidenceOf(a), a, unfinished), ToolErrorCode.INVALID_INPUT);
    }

    @Test
    void 그룹이_없어도_완료를_보고할_수_있다() {
        analyzeAll();
        nextStage("GROUPING", "GROUPING");

        ok(tools.completeGrouping("p1", List.of(a, b), List.of(a, b), List.of()));
    }

    @Test
    void 그룹_제출은_완료_보고에_필요한_한도를_남긴다() {
        analyzeAll();
        nextStage("GROUPING", "GROUPING");
        limit("SUBMIT", "STAGE", 2);
        jdbc.update("UPDATE request_budget SET used_value = 0 WHERE request_id = ? AND scope_type = 'STAGE'", request);
        long group = ok(group("g1", observedProgram(), List.of(), evidenceOf(a), a)).id();

        assertFailed(group("g2", observedProgram(), List.of(), evidenceOf(b), b), ToolErrorCode.BUDGET_EXCEEDED);
        assertFailed(relationship("r1", "이유", evidenceOf(a)), ToolErrorCode.BUDGET_EXCEEDED);
        ok(tools.completeGrouping("p1", List.of(a, b), List.of(b), List.of(group)));
    }

    @Test
    void 이번_요청에서_확인하지_못한_프로그램은_그룹으로_제출할_수_없다() {
        analyzeAll();
        nextStage("GROUPING", "GROUPING");
        long notObserved = data.confirmedProgram();
        long suspected = observedProgram();
        long notScanned = observedProgram();
        String suspectedProof = programEvidence(suspected);
        jdbc.update("UPDATE temp_program_observation SET installation_status = 'UNKNOWN' WHERE program_id = ?", suspected);
        jdbc.update("UPDATE temp_program_observation SET installation_status = 'UNKNOWN', collected_at = NULL"
                + " WHERE program_id = ?", notScanned);

        for (long program : List.of(notObserved, suspected, notScanned)) {
            assertFailed(groupWith("g1", program, List.of(evidenceOf(a)), a), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        }
        assertFailed(groupWith("g1", suspected, List.of(evidenceOf(a), suspectedProof), a), ToolErrorCode.EVIDENCE_OUTDATED);
        assertThat(data.count("temp_group", "request_id = ?", request)).isZero();
    }

    @Test
    void 대상이나_프로그램_한쪽의_근거만으로는_그룹에_넣을_수_없다() {
        analyzeAll();
        nextStage("GROUPING", "GROUPING");
        long program = observedProgram("C:\\elsewhere-" + UUID.randomUUID());
        String proof = programEvidence(program);

        assertFailed(groupWith("g1", program, List.of(evidenceOf(a)), a), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertFailed(groupWith("g1", program, List.of(proof), a), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertFailed(groupWith("g1", program, List.of(proof, evidenceOf(a)), a), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        String other = evidenceWriter.ofRelatedPath(observations.findTarget(request, a).orElseThrow(), observedProgram(),
                "find_related_paths", "다른 프로그램");
        assertFailed(groupWith("g1", program, List.of(proof, other), a), ToolErrorCode.INSUFFICIENT_EVIDENCE);
    }

    @Test
    void 구성원마다_관련_경로나_관계로_프로그램과_이어져야_한다() {
        analyzeAll();
        String relationship = ok(relationship("r1", "이유", evidenceOf(a))).evidenceId();
        nextStage("GROUPING", "GROUPING");
        long program = observedProgram("C:\\elsewhere-" + UUID.randomUUID());
        String related = evidenceWriter.ofRelatedPath(observations.findTarget(request, a).orElseThrow(), program,
                "find_related_paths", "연관=PROPOSAL");

        ToolResponse<Submitted> partly = groupWith("g1", program, List.of(related), a, b);
        assertFailed(partly, ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertThat(partly.error().message()).contains("[" + b + "]");
        assertFailed(groupWith("g1", program, List.of(relationship), a, b), ToolErrorCode.INSUFFICIENT_EVIDENCE);

        ok(groupWith("g1", program, List.of(related), a));
        ok(groupWith("g2", program, List.of(related, relationship), a, b));
    }

    /** 이전에 확정한 구성원은 다시 확인한 프로그램의 근거로 계속 묶을 수 있고, 제출하지 않으면 확정 그룹은 그대로이다. */
    @Test
    void 이전에_확정한_구성원은_그룹에_계속_포함할_수_있다() {
        long target = confirmedTarget("m", "d", "c");
        ok(result("s1", target, DecisionStatus.NOT_CANDIDATE, evidenceOf(target)));
        long program = observedProgram("C:\\elsewhere-" + UUID.randomUUID());
        jdbc.update("INSERT INTO program_target VALUES (?, ?, 'old', 'VALID')", program, target);
        nextStage("GROUPING", "GROUPING");

        assertFailed(groupWith("g1", program, List.of(evidenceOf(target)), target), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        ok(groupWith("g1", program, List.of(programEvidence(program)), target));
        jdbc.update("UPDATE program_target SET validity_status = 'NEEDS_REVIEW' WHERE program_id = ?", program);
        assertFailed(groupWith("g2", program, List.of(programEvidence(program)), target), ToolErrorCode.INSUFFICIENT_EVIDENCE);
    }

    // ---- 이전 묶음 ----

    @Test
    void 이전_세션의_서버는_다음_묶음에_새로_제출할_수_없고_처리된_제출만_다시_확인한다() {
        String proof = evidenceOf(a);
        Submitted first = ok(result("s1", a, DecisionStatus.CANDIDATE, proof));
        SubmissionTools old = tools;
        nextStage("ANALYZING", "BATCH_ANALYSIS", a);

        ToolResponse<Submitted> late = old.submitAnalysisResult("s2", a, DecisionStatus.ON_HOLD, "용도", "사실", "추론", "범위",
                List.of(proof));
        assertFailed(late, ToolErrorCode.BATCH_CLOSED);
        assertFailed(old.submitAnalysisResult("s3", a, null, "용도", "사실", "추론", "범위", List.of(proof)),
                ToolErrorCode.INVALID_INPUT);

        assertThat(used("INVALID_SUBMISSION", "BATCH")).as("다음 묶음의 한도를 사용하지 않는다").isZero();
        assertThat(queries.findResultByTarget(request, a).orElseThrow().decisionStatus()).isEqualTo(DecisionStatus.CANDIDATE);
        assertThat(ok(old.submitAnalysisResult("s1", a, DecisionStatus.CANDIDATE, "용도", "사실 s1", "추론 s1", "직속 항목",
                List.of(proof)))).isEqualTo(new Submitted(first.id(), true, null));
    }

    // ---- 재검토 ----

    @Test
    void 영향받는_대상만_재검토로_표시하고_재분석을_제출하면_해제한다() {
        String fromMember = evidenceOf(a);
        ok(result("s1", a, DecisionStatus.CANDIDATE, evidenceOf(a)));
        ok(result("s2", b, DecisionStatus.CANDIDATE, evidenceOf(b)));
        long program = observedProgram();
        nextStage("GROUPING", "GROUPING");
        assertFailed(group("g1", program, List.of(b), fromMember, a), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertThat(data.count("temp_group", "request_id = ?", request)).as("검증에 실패하면 그룹도 저장하지 않는다").isZero();

        ok(group("g1", program, List.of(a), fromMember, a));
        assertThat(queries.findResultByTarget(request, a).orElseThrow().reviewStatus()).isEqualTo(ResultReviewStatus.NEEDS_REVIEW);
        assertThat(requestTargets.find(request, a).orElseThrow().reanalysisRequired()).isTrue();
        assertThat(requestTargets.find(request, b).orElseThrow().reanalysisRequired()).isFalse();

        nextStage("REANALYZING", "REANALYSIS", a);
        ok(result("s3", a, DecisionStatus.NOT_CANDIDATE, evidenceOf(a)));
        assertThat(queries.findResultByTarget(request, a).orElseThrow().reviewStatus())
                .isEqualTo(ResultReviewStatus.PENDING_VALIDATION);
        assertThat(requestTargets.find(request, a).orElseThrow().reanalysisRequired()).isFalse();
    }

    @Test
    void 관계가_바뀌면_의존한_판단을_재검토로_표시하고_이전_근거를_거부한다() {
        Submitted before = ok(relationship("r1", "이유", evidenceOf(a)));
        ok(result("s1", b, DecisionStatus.CANDIDATE, before.evidenceId(), evidenceOf(b)));

        Submitted after = ok(relationship("r2", "바뀐 이유", evidenceOf(a)));

        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.evidenceId()).isNotEqualTo(before.evidenceId());
        assertThat(queries.findResultByTarget(request, b).orElseThrow().reviewStatus()).isEqualTo(ResultReviewStatus.NEEDS_REVIEW);
        assertFailed(result("s2", b, DecisionStatus.CANDIDATE, before.evidenceId(), evidenceOf(b)),
                ToolErrorCode.EVIDENCE_OUTDATED);
        ok(result("s2", b, DecisionStatus.CANDIDATE, after.evidenceId(), evidenceOf(b)));
    }

    @Test
    void 재분석에서_새_관계를_발견하면_구성원의_그룹을_재검토로_표시한다() {
        analyzeAll();
        nextStage("GROUPING", "GROUPING");
        long group = ok(group("g1", observedProgram(), List.of(), evidenceOf(a), a)).id();
        ok(relationship("r0", "그룹화 도중의 관계", evidenceOf(a)));
        assertThat(queries.findValidGroups(request)).extracting(TempGroup::id).containsExactly(group);

        nextStage("REANALYZING", "REANALYSIS", a);
        ok(relationship("r1", "그룹화 도중의 관계", evidenceOf(a)));
        assertThat(queries.findValidGroups(request)).as("내용이 같으면 그대로 둔다").hasSize(1);
        ok(relationship("r2", "재분석에서 바뀐 관계", evidenceOf(a)));
        assertThat(queries.findValidGroups(request)).isEmpty();
    }

    // ---- 준비 ----

    private ToolGuard guard(Duration submitTimeLimit) {
        return new ToolGuard(request, batch, recorder, requests, budgets, new PersonalDataMasker(List.of("gildong")),
                submitTimeLimit, Duration.ofMillis(200));
    }

    private void analyzeAll() {
        ok(result("a-" + a, a, DecisionStatus.CANDIDATE, evidenceOf(a)));
        ok(result("b-" + b, b, DecisionStatus.NOT_CANDIDATE, evidenceOf(b)));
    }

    private ToolResponse<Submitted> result(String id, long target, DecisionStatus decision, String... proof) {
        return tools.submitAnalysisResult(id, target, decision, "용도", "사실 " + id, "추론 " + id, "직속 항목", List.of(proof));
    }

    private ToolResponse<Submitted> relationship(String id, String reasoning, String... proof) {
        return tools.submitRelationship(id, "CACHE_OF",
                List.of(new RelatedTarget(a, "OWNER"), new RelatedTarget(b, "CACHE")), reasoning, List.of(proof));
    }

    /** 대상의 근거에 프로그램의 근거를 더해 제출한다. */
    private ToolResponse<Submitted> group(String id, long program, List<Long> reanalysis, String proof, long... members) {
        return group(id, program, reanalysis, List.of(proof, programEvidence(program)), members);
    }

    private ToolResponse<Submitted> groupWith(String id, long program, List<String> proof, long... members) {
        return group(id, program, List.of(), proof, members);
    }

    private ToolResponse<Submitted> group(String id, long program, List<Long> reanalysis, List<String> proof, long... members) {
        return tools.submitGroup(id, program, Arrays.stream(members)
                .mapToObj(m -> new GroupMember(m, List.of(ProgramTargetRole.CACHE))).toList(), "이유", proof, reanalysis);
    }

    private void nextStage(String requestStatus, String batchStage, long... targetIds) {
        startSession(data.nextStage(request, requestStatus, batchStage, targetIds));
    }

    /** 테스트 대상이 모두 설치 위치 안에 있는 프로그램 */
    private long observedProgram() {
        return observedProgram(root);
    }

    private long observedProgram(String installLocation) {
        long program = data.confirmedProgram();
        observations.saveProgram(new ProgramObservation(request, program, "1", installLocation, InstallationStatus.INSTALLED,
                NOW, null, ProgramChangeStatus.NEW_OBSERVATION));
        return program;
    }

    private String programEvidence(long program) {
        return evidenceWriter.ofProgram(observations.findProgram(request, program).orElseThrow(), "get_installed_programs",
                "이름=p");
    }

    /** 이전에 확정했고 이번 요청에서 지문 m, d, c로 관찰한 대상 */
    private long confirmedTarget(String tree, String direct, String coverage) {
        long id = target("c", ProtectionStatus.GENERAL, false);
        jdbc.update("UPDATE target SET registration_status = 'CONFIRMED', created_request_id = NULL, volume_id = 'v' WHERE id = ?",
                id);
        jdbc.update("INSERT INTO target_metadata VALUES (?, NULL, 'GENERAL', ?, 0, ?, ?, 100, ?, 'COMPLETE')", id,
                NOW.toString(), coverage, tree, direct);
        jdbc.update("INSERT INTO analysis_batch_target VALUES (?, ?, ?)", request, batch, id);
        return id;
    }

    /** 확정 근거를 이번 요청에서 볼 수 있게 이전 판단에 연결한다. */
    private void previousResult(long target, long evidenceId) {
        jdbc.update("INSERT OR IGNORE INTO analysis_result (target_id, purpose, decision_status, confirmed_facts, inference,"
                + " analysis_scope, analyzed_at, validity_status) VALUES (?, 'p', 'CANDIDATE', 'f', 'i', 's', ?, 'VALID')",
                target, NOW.toString());
        jdbc.update("INSERT INTO analysis_evidence SELECT id, ? FROM analysis_result WHERE target_id = ?", evidenceId, target);
    }

    private long target(String name, ProtectionStatus protection, boolean guarded) {
        String path = name.contains("\\") ? name : root + "\\" + name;
        long id = targets.insertProvisional(request, null, name, TargetType.DIRECTORY, path);
        requestTargets.add(request, id, RequestScope.INITIAL);
        observations.saveTarget(new TargetObservation(request, id, NOW, protection, NOW, CoverageStatus.COMPLETE, 0, "c", "m",
                100L, "d", ScanStatus.SUCCESS, ChangeStatus.NEW_OBSERVATION, 0, guarded, "v"));
        return id;
    }

    private String evidenceOf(long target) {
        return evidenceOf(target, "크기=100");
    }

    private String evidenceOf(long target, String content) {
        return evidenceWriter.ofTarget(observations.findTarget(request, target).orElseThrow(), "get_metadata", content);
    }

    private static long number(String evidenceId) {
        return Long.parseLong(evidenceId.substring(2));
    }

    private void limit(String type, String scope, long limit) {
        jdbc.update("UPDATE request_budget SET limit_value = ? WHERE request_id = ? AND budget_type = ? AND scope_type = ?",
                limit, request, type, scope);
    }

    private long used(String type, String scope) {
        return jdbc.queryForObject("SELECT sum(used_value) FROM request_budget WHERE request_id = ? AND budget_type = ?"
                + " AND scope_type = ?", Long.class, request, type, scope);
    }

    private void assertInvalidReport(List<Long> reviewed, List<Long> ungrouped, List<Long> groups) {
        assertFailed(tools.completeGrouping("p1", reviewed, ungrouped, groups), ToolErrorCode.INVALID_INPUT);
    }

    private void assertNothingSaved() {
        for (String table : List.of("temp_analysis_result", "temp_relationship", "temp_group", "submission_receipt")) {
            assertThat(data.count(table, "request_id = ?", request)).as(table).isZero();
        }
        assertThat(used("SUBMIT", "REQUEST")).isZero();
    }

    private static Submitted ok(ToolResponse<Submitted> response) {
        assertThat(response.status()).as(response.toString()).isEqualTo(Status.SUCCESS);
        return response.data();
    }

    private static void assertFailed(ToolResponse<?> response, ToolErrorCode code) {
        assertThat(response.status()).as(response.toString()).isEqualTo(Status.FAILED);
        assertThat(response.error().code()).as(response.toString()).isEqualTo(code);
        assertThat(response.data()).isNull();
    }
}
