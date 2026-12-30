package com.aiagent.mcpserver.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.aiagent.core.model.*;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.TempSubmissionQueryRepository;
import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;
import com.aiagent.mcpserver.repository.BudgetUsageRepository.Scope;
import com.aiagent.mcpserver.repository.SubmissionRecorder.Outcome;
import com.aiagent.mcpserver.repository.SubmissionRejectedException.Reason;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class SubmissionRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-30T01:00:00Z");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        Path path = tempDir.resolve("mcp.db");
        TestDatabase.create(path);
        registry.add("pc-agent.database.path", () -> path);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired SubmissionRecorder recorder;
    @Autowired TempSubmissionRepository submissions;
    @Autowired BudgetUsageRepository budgets;
    @Autowired TempSubmissionQueryRepository queries;

    TestData data;
    long request;
    long target;
    long batch;

    @BeforeEach
    void setUp() {
        data = new TestData(jdbc);
        request = data.request();
        target = data.confirmedTarget();
        data.allow(request, target);
        batch = data.batch(request, target);
    }

    @Test
    void 같은_제출을_재시도해도_중복_저장하지_않는다() {
        Outcome first = submitResult("s1", "h1", null);
        Outcome retry = submitResult("s1", "h1", null);

        assertThat(first.duplicate()).isFalse();
        assertThat(retry).isEqualTo(new Outcome(first.resultId(), true));
        TempAnalysisResult saved = queries.findResultByTarget(request, target).orElseThrow();
        assertThat(saved.id()).isEqualTo(first.resultId());
        assertThat(saved.reviewStatus()).isEqualTo(ResultReviewStatus.PENDING_VALIDATION);
        assertThat(saved.estimatedReclaimableBytes()).isNull();
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isEqualTo(1);
    }

    @Test
    void 같은_제출_ID로_다른_내용을_보내면_거부한다() {
        submitResult("s1", "h1", 0L);

        assertRejected(Reason.SUBMISSION_ID_CONFLICT, () -> submitResult("s1", "h2", 9L));

        assertThat(queries.findResultByTarget(request, target).orElseThrow().estimatedReclaimableBytes()).isZero();
    }

    @Test
    void 재분석하면_결과를_대체하고_이전_영수증은_유지한다() {
        Outcome first = submitResult("s1", "h1", 1L);
        jdbc.update("UPDATE temp_analysis_result SET review_status = 'NEEDS_REVIEW' WHERE id = ?", first.resultId());

        Outcome second = submitResult("s2", "h2", 2L);

        assertThat(second).isEqualTo(new Outcome(first.resultId(), false));
        TempAnalysisResult saved = queries.findResultByTarget(request, target).orElseThrow();
        assertThat(saved.estimatedReclaimableBytes()).isEqualTo(2);
        assertThat(saved.reviewStatus()).isEqualTo(ResultReviewStatus.PENDING_VALIDATION);
        assertThat(submitResult("s1", "h1", 1L).duplicate()).isTrue();
        assertThat(queries.findResultByTarget(request, target).orElseThrow().submissionId()).isEqualTo("s2");
    }

    @Test
    void 취소_후_새_제출은_거부하고_기존_제출의_재시도에는_응답한다() {
        Outcome recorded = submitResult("s1", "h1", null);
        jdbc.update("UPDATE analysis_request SET cancel_requested_at = '2026-12-30T02:00:00Z' WHERE id = ?", request);

        assertRejected(Reason.REQUEST_CLOSED, () -> submitResult("s2", "h2", null));
        assertRejected(Reason.REQUEST_CLOSED, () -> recorder.writeWhileOpen(request, () -> 1));
        assertThat(submitResult("s1", "h1", null)).isEqualTo(new Outcome(recorded.resultId(), true));
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isEqualTo(1);
    }

    @Test
    void 종료되었거나_없는_요청에는_제출할_수_없다() {
        jdbc.update("UPDATE analysis_request SET status = 'ENDED' WHERE id = ?", request);

        assertRejected(Reason.REQUEST_CLOSED, () -> submitResult("s1", "h1", null));
        assertThatThrownBy(() -> recorder.writeWhileOpen(999_999, () -> 1)).isInstanceOf(RequestAccessException.class);
    }

    /** 제출이 상태를 확인한 뒤 커밋하기 전까지는 다른 연결의 취소가 끼어들 수 없다. */
    @Test
    void 진행_중인_제출이_끝날_때까지_취소가_기다린다() throws Exception {
        CountDownLatch cancelStarted = new CountDownLatch(1);
        CompletableFuture<Void> cancel = new CompletableFuture<>();

        recorder.submit(request, "s1", "submit_analysis_result", "h1", () -> {
            CompletableFuture.runAsync(() -> {
                cancelStarted.countDown();
                jdbc.update("UPDATE analysis_request SET cancel_requested_at = '2026-12-30T02:00:00Z' WHERE id = ?", request);
            }).whenComplete((ok, error) -> {
                if (error == null) {
                    cancel.complete(null);
                } else {
                    cancel.completeExceptionally(error);
                }
            });
            await(cancelStarted);
            assertThatThrownBy(() -> cancel.get(300, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            return submissions.saveResult(result("s1", null), List.of());
        });
        cancel.get(5, TimeUnit.SECONDS);

        assertThat(queries.findResultByTarget(request, target)).isPresent();
        assertRejected(Reason.REQUEST_CLOSED, () -> submitResult("s2", "h2", null));
    }

    @Test
    void 제출에_실패하면_결과와_영수증과_예산_사용량이_남지_않는다() {
        jdbc.update("INSERT INTO request_budget VALUES (?, 'SUBMIT', 5, 0, 'REQUEST', 'r')", request);

        assertThatThrownBy(() -> transaction.execute(status -> {
            budgets.consume(request, "SUBMIT", 1, List.of(new Scope(BudgetScope.REQUEST, "r")));
            return recorder.submit(request, "s1", "submit_analysis_result", "h1",
                    () -> submissions.saveResult(result("s1", null), List.of(EvidenceRef.temporary(999_999))));
        })).hasStackTraceContaining("FOREIGN KEY constraint failed");

        assertThat(queries.findResults(request, 10, 0)).isEmpty();
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isZero();
        assertThat(data.count("request_budget", "request_id = ? AND used_value = 0", request)).isEqualTo(1);
    }

    @Test
    void 트랜잭션_없이는_제출을_저장할_수_없다() {
        assertThatThrownBy(() -> submissions.saveResult(result("s1", null), List.of()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void 다른_요청의_데이터를_참조해_제출할_수_없다() {
        long other = data.request();
        long hidden = data.confirmedTarget();
        data.allow(other, hidden);
        long hiddenEvidence = data.confirmedEvidence(hidden);
        long foreignTempEvidence = jdbc.queryForObject("INSERT INTO temp_evidence (request_id, type, source, content, collected_at)"
                + " VALUES (?, 'METADATA', 's', 'c', 't') RETURNING id", Long.class, other);
        long foreignProgram = data.provisionalProgram(other);

        assertThatThrownBy(() -> submitGroup("g1", data.confirmedProgram(), hidden))
                .hasStackTraceContaining("FOREIGN KEY constraint failed");
        assertThatThrownBy(() -> submitGroup("g2", foreignProgram, target)).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> recorder.submit(request, "s1", "t", "h", () -> submissions.saveResult(
                result("s1", null), List.of(EvidenceRef.confirmed(hiddenEvidence))))).isInstanceOf(RequestAccessException.class);
        assertThatThrownBy(() -> recorder.submit(request, "s1", "t", "h", () -> submissions.saveResult(
                result("s1", null), List.of(EvidenceRef.temporary(foreignTempEvidence)))))
                .hasStackTraceContaining("FOREIGN KEY constraint failed");
        assertThat(data.count("submission_receipt", "request_id = ?", request)).isZero();
        assertThat(queries.findGroups(request, 10, 0)).isEmpty();
    }

    @Test
    void 관계는_현재_세대로_저장되고_같은_키면_대체된다() {
        long proof = data.confirmedEvidence(target);
        jdbc.update("UPDATE analysis_request SET grouping_revision = 3 WHERE id = ?", request);
        long id = submitRelationship("r1", List.of(new RelationshipMember(target, "OWNER"),
                new RelationshipMember(target, "CACHE")), proof);
        assertThat(submitRelationship("r2", List.of(new RelationshipMember(target, "CACHE")), proof)).isEqualTo(id);

        assertThat(queries.findRelationships(request, 10, 0)).containsExactly(new TempRelationship(id, request, batch,
                "r2", "key", "example", "reason", 3, SubmissionReviewStatus.VALID));
        assertThat(queries.findRelationshipMembers(request, id)).containsExactly(new RelationshipMember(target, "CACHE"));
        assertThat(queries.findRelationshipEvidence(request, id)).containsExactly(EvidenceRef.confirmed(proof));
        assertThat(queries.findRelationshipMembers(data.request(), id)).isEmpty();
    }

    /** 바뀐 관계 -> 근거 -> 다른 관계 -> 근거 -> 결과와 그룹까지 재검토로 표시한다. */
    @Test
    void 관계의_내용이_바뀌면_의존한_데이터를_재검토로_표시한다() {
        Dependents d = submitDependents();

        submitRelationship("r1-again", "key", "reason", EvidenceRef.confirmed(d.proof));
        assertDependents(d, "VALID", "VALID", "PENDING_VALIDATION");

        submitRelationship("r2", "key", "changed", EvidenceRef.confirmed(d.proof));
        assertDependents(d, "CHANGED", "NEEDS_REVIEW", "NEEDS_REVIEW");
        assertThat(reviewStatus("temp_relationship", d.relationship)).isEqualTo("VALID");
        assertThat(data.count("submission_receipt", "request_id = ?", request)).as("영수증은 유지").isEqualTo(6);
    }

    @Test
    void 새_세대에서_관계를_대체하면_이전_세대의_관계와_의존_데이터를_표시한다() {
        Dependents d = submitDependents();
        jdbc.update("UPDATE analysis_request SET grouping_revision = 1 WHERE id = ?", request);

        long next = submitRelationship("r2", "key", "reason", EvidenceRef.confirmed(d.proof));

        assertThat(next).isNotEqualTo(d.relationship);
        assertThat(reviewStatus("temp_relationship", d.relationship)).isEqualTo("SUPERSEDED");
        assertThat(reviewStatus("temp_relationship", next)).isEqualTo("VALID");
        assertDependents(d, "CHANGED", "NEEDS_REVIEW", "NEEDS_REVIEW");
    }

    @Test
    void 재검토_표시에_실패하면_관계_변경도_저장하지_않는다() {
        Dependents d = submitDependents();
        jdbc.execute("CREATE TRIGGER fail_review BEFORE UPDATE OF review_status ON temp_group"
                + " BEGIN SELECT RAISE(ABORT, 'injected'); END");
        try {
            assertThatThrownBy(() -> submitRelationship("r2", "key", "changed", EvidenceRef.confirmed(d.proof)))
                    .hasStackTraceContaining("injected");
        } finally {
            jdbc.execute("DROP TRIGGER fail_review");
        }

        assertThat(jdbc.queryForObject("SELECT reasoning FROM temp_relationship WHERE id = ?", String.class, d.relationship))
                .isEqualTo("reason");
        assertDependents(d, "VALID", "VALID", "PENDING_VALIDATION");
        assertThat(data.count("submission_receipt", "request_id = ? AND submission_id = 'r2'", request)).isZero();
    }

    private record Dependents(long proof, long relationship, long indirect, long firstEvidence, long secondEvidence,
            long result, long group) {
    }

    private Dependents submitDependents() {
        long proof = data.confirmedEvidence(target);
        long relationship = submitRelationship("r1", "key", "reason", EvidenceRef.confirmed(proof));
        long first = relationshipEvidence(relationship);
        long indirect = submitRelationship("indirect", "indirect", "reason", EvidenceRef.temporary(first));
        long second = relationshipEvidence(indirect);
        long result = recorder.submit(request, "s1", "submit_analysis_result", "s1",
                () -> submissions.saveResult(result("s1", null), List.of(EvidenceRef.temporary(second)))).resultId();
        long group = recorder.submit(request, "g1", "submit_group", "g1", () -> submissions.saveGroup(request, batch, "g1",
                data.confirmedProgram(), "r", List.of(new TempGroupMember(target, false, Set.of(ProgramTargetRole.CACHE))),
                List.of(EvidenceRef.temporary(second)))).resultId();
        return new Dependents(proof, relationship, indirect, first, second, result, group);
    }

    private void assertDependents(Dependents d, String evidence, String link, String result) {
        for (long id : List.of(d.firstEvidence, d.secondEvidence)) {
            assertThat(jdbc.queryForObject("SELECT validity_status FROM temp_evidence WHERE id = ?", String.class, id))
                    .isEqualTo(evidence);
        }
        assertThat(reviewStatus("temp_relationship", d.indirect)).isEqualTo(link);
        assertThat(reviewStatus("temp_group", d.group)).isEqualTo(link);
        assertThat(reviewStatus("temp_analysis_result", d.result)).isEqualTo(result);
    }

    private String reviewStatus(String table, long id) {
        return jdbc.queryForObject("SELECT review_status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private long relationshipEvidence(long relationship) {
        return jdbc.queryForObject("INSERT INTO temp_evidence (request_id, type, source, content, collected_at,"
                + " source_temp_relationship_id) VALUES (?, 'RELATIONSHIP', 's', 'c', 't', ?) RETURNING id", Long.class, request,
                relationship);
    }

    private long submitRelationship(String submissionId, String key, String reasoning, EvidenceRef evidence) {
        return recorder.submit(request, submissionId, "submit_relationship", submissionId, () -> submissions.saveRelationship(
                request, batch, submissionId, key, "example", reasoning, List.of(new RelationshipMember(target, "OWNER")),
                List.of(evidence))).resultId();
    }

    @Test
    void 보고된_그룹이_바뀌면_완료_보고를_무효화한다() {
        long program = data.confirmedProgram();
        long group = submitGroup("g1", program, target);
        long report = submitReport("p1", group);
        jdbc.update("UPDATE temp_grouping_report SET validation_status = 'SUCCEEDED' WHERE id = ?", report);

        assertThat(submitGroup("g2", program, target)).isEqualTo(group);

        assertThat(queries.findReport(request, 0).orElseThrow().validationStatus()).isEqualTo(ReportValidationStatus.INVALIDATED);
        assertThat(queries.findGroupMembers(request, group)).containsExactly(
                new TempGroupMember(target, true, Set.of(ProgramTargetRole.CACHE, ProgramTargetRole.SHARED)));
        assertThat(submitReport("p2", group)).isEqualTo(report);
        assertThat(queries.findReport(request, 0).orElseThrow().validationStatus()).isEqualTo(ReportValidationStatus.PENDING);
        assertThat(queries.findReportTargets(request, report)).containsExactly(new GroupingReportTarget(target, false));
        assertThat(queries.findReportGroupIds(request, report)).containsExactly(group);
    }

    @Test
    void 예산은_모든_범위에서_함께_차감되거나_모두_취소된다() {
        jdbc.update("INSERT INTO request_budget VALUES (?, 'QUERY', 5, 0, 'REQUEST', 'r'), (?, 'QUERY', 1, 0, 'TARGET', 't')",
                request, request);
        List<Scope> scopes = List.of(new Scope(BudgetScope.REQUEST, "r"), new Scope(BudgetScope.TARGET, "t"));

        budgets.consume(request, "QUERY", 1, scopes);
        assertRejected(Reason.BUDGET_EXCEEDED, () -> budgets.consume(request, "QUERY", 1, scopes));
        assertRejected(Reason.BUDGET_EXCEEDED, () -> budgets.consume(request, "SUBMIT", 1, scopes));

        assertThat(jdbc.queryForList("SELECT used_value FROM request_budget WHERE request_id = ?", Long.class, request))
                .containsExactly(1L, 1L);
    }

    private Outcome submitResult(String submissionId, String payloadHash, Long reclaimable) {
        return recorder.submit(request, submissionId, "submit_analysis_result", payloadHash,
                () -> submissions.saveResult(result(submissionId, reclaimable), List.of()));
    }

    private long submitRelationship(String submissionId, List<RelationshipMember> members, long proof) {
        return recorder.submit(request, submissionId, "submit_relationship", submissionId, () -> submissions.saveRelationship(
                request, batch, submissionId, "key", "example", "reason", members, List.of(EvidenceRef.confirmed(proof)))).resultId();
    }

    private long submitGroup(String submissionId, long program, long member) {
        return recorder.submit(request, submissionId, "submit_group", submissionId, () -> submissions.saveGroup(request, batch,
                submissionId, program, "r", List.of(new TempGroupMember(member, true,
                        Set.of(ProgramTargetRole.CACHE, ProgramTargetRole.SHARED))), List.of())).resultId();
    }

    private long submitReport(String submissionId, long group) {
        return recorder.submit(request, submissionId, "complete_grouping", submissionId, () -> submissions.saveReport(request,
                batch, submissionId, NOW, List.of(new GroupingReportTarget(target, false)), List.of(group))).resultId();
    }

    private TempAnalysisResult result(String submissionId, Long reclaimable) {
        return new TempAnalysisResult(null, request, batch, target, submissionId, "p", DecisionStatus.ON_HOLD, "f", "i",
                "s", NOW, null, null, null, null, reclaimable);
    }

    private static void assertRejected(Reason reason, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(SubmissionRejectedException.class,
                e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
