package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.Storage;
import com.aiagent.core.model.DecisionStatus;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.EvidenceType;
import com.aiagent.core.model.GroupingReportTarget;
import com.aiagent.core.model.ProgramTargetRole;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.model.TempAnalysisResult;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.model.TempGroupMember;
import com.aiagent.core.repository.TempEvidenceRepository;
import com.aiagent.mcpserver.McpServerApplication;
import com.aiagent.mcpserver.repository.SubmissionRecorder;
import com.aiagent.mcpserver.repository.SubmissionRejectedException;
import com.aiagent.mcpserver.repository.SubmissionRejectedException.Reason;
import com.aiagent.mcpserver.repository.TempSubmissionRepository;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** 실제 MCP 서버의 컨텍스트와 제출 코드를 같은 DB 파일에 연결해 확정과의 연동을 검증한다. */
class McpSubmissionIntegrationTest extends FinalizationTestSupport {

    private static ConfigurableApplicationContext mcp;

    SubmissionRecorder recorder;
    TempSubmissionRepository submissions;
    TempEvidenceRepository evidence;
    long target;

    @BeforeAll
    static void startMcpServer() {
        // 테스트 classpath에는 Flyway가 함께 있으므로, 실제 MCP 서버처럼 마이그레이션하지 않도록 끈다.
        mcp = new SpringApplicationBuilder(McpServerApplication.class).web(WebApplicationType.NONE).run(
                "--pc-agent.database.path=" + tempDir.resolve("finalization.db"),
                "--pc-agent.database.create-if-missing=false", "--spring.flyway.enabled=false");
    }

    @AfterAll
    static void stopMcpServer() {
        mcp.close();
    }

    @BeforeEach
    void prepareTarget() {
        recorder = mcp.getBean(SubmissionRecorder.class);
        submissions = mcp.getBean(TempSubmissionRepository.class);
        evidence = mcp.getBean(TempEvidenceRepository.class);
        target = confirmed("\\a");
        observe(target, "h", 5);
        assign(target, "COMPLETED");
    }

    @Test
    void 제출한_관계와_판단과_그룹을_확정한다() {
        long program = data.confirmedProgram();
        long relationship = submitRelationship("r1", "reason");
        submitResult("s1", relationshipEvidenceOf(relationship));
        long group = recorder.submit(request, "g1", "submit_group", "g1", () -> submissions.saveGroup(request, batch, "g1",
                program, "r", List.of(new TempGroupMember(target, false, Set.of(ProgramTargetRole.CACHE))),
                List.of(EvidenceRef.temporary(targetEvidence())))).resultId();
        submitReport("p1", List.of(), List.of(group));

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(resultOf(target).get("purpose")).isEqualTo("s1");
        assertThat(data.count("relationship", "relationship_key = ?", "k" + root)).isEqualTo(1);
        assertThat(data.count("program_target", "program_id = ? AND target_id = ?", program, target)).isEqualTo(1);
        assertThat(temporaryRows()).isZero();
    }

    @Test
    void 확정이_시작되면_이후의_제출을_거부한다() {
        submitResult("s1", targetEvidence());
        submitReport("p1", List.of(target), List.of());
        service = interruptedBy(() -> {
            assertClosed(() -> submitResult("s2", 0));
            assertClosed(this::targetEvidence);
        });

        assertThat(complete().storage()).isEqualTo(Storage.SAVED);

        assertThat(resultOf(target).get("purpose")).isEqualTo("s1");
    }

    /** 확정은 진행 중인 제출의 커밋을 기다리고, 그 내용까지 포함해 판단한다. */
    @Test
    void 먼저_시작한_제출이_끝난_뒤에_확정한다() throws Exception {
        long proof = targetEvidence();
        submitResult("s1", proof);
        submitReport("p1", List.of(target), List.of());
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> submit = CompletableFuture.runAsync(
                () -> recorder.submit(request, "s2", "submit_analysis_result", "s2", () -> {
                    long id = submissions.saveResult(result("s2"), List.of(EvidenceRef.temporary(proof)));
                    writing.countDown();
                    await(commit);
                    return id;
                }));
        await(writing);
        CompletableFuture<RequestResultView> complete = CompletableFuture.supplyAsync(this::complete);
        assertThatThrownBy(() -> complete.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        commit.countDown();

        submit.get(5, TimeUnit.SECONDS);
        assertThat(complete.get(10, TimeUnit.SECONDS).storage()).isEqualTo(Storage.SAVED);
        assertThat(resultOf(target).get("purpose")).isEqualTo("s2");
    }

    @Test
    void 관계를_다시_제출하면_이전_관계에_의존한_판단은_확정하지_않는다() {
        long relationship = submitRelationship("r1", "reason");
        long proof = relationshipEvidenceOf(relationship);
        submitResult("s1", proof);
        assertThat(submitRelationship("r2", "changed")).isEqualTo(relationship);
        submitReport("p1", List.of(target), List.of());

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.PARTIALLY_COMPLETED);
        assertThat(view(view, target).notSavedReason()).isEqualTo(ExclusionReason.REVIEW_REQUIRED);
        assertThat(data.count("analysis_result", "target_id = ?", target)).isZero();
    }

    /** 재검토 표시를 재분석으로 해제하더라도 바뀌기 전 관계의 근거를 다시 사용할 수는 없다. */
    @Test
    void 관계가_바뀐_뒤에는_새_근거로_다시_분석해야_확정된다() {
        long relationship = submitRelationship("r1", "reason");
        long stale = relationshipEvidenceOf(relationship);
        submitRelationship("r2", "changed");
        submitResult("s1", stale);
        submitReport("p1", List.of(target), List.of());
        long first = request;
        assertThat(view(complete(), target).notSavedReason()).isEqualTo(ExclusionReason.EVIDENCE_INVALID);
        assertThat(data.count("analysis_request", "id = ?", first)).isZero();

        createRequest();
        prepareTarget();
        submitRelationship("r1", "reason");
        relationship = submitRelationship("r2", "changed");
        submitResult("s1", relationshipEvidenceOf(relationship));
        submitReport("p1", List.of(target), List.of());

        assertThat(complete().completion()).isEqualTo(Completion.COMPLETED);
        assertThat(resultOf(target).get("purpose")).isEqualTo("s1");
    }

    private RequestResultView complete() {
        return service.complete(request, FinalizationInput.NONE);
    }

    private long targetEvidence() {
        return recorder.writeWhileOpen(request, () -> evidence.insert(new TempEvidence(null, request, EvidenceType.METADATA,
                "s", "c", null, "content", Instant.now(), target, null, null, "h-t", "h-d", "h-c", null)));
    }

    private long relationshipEvidenceOf(long relationship) {
        return recorder.writeWhileOpen(request, () -> evidence.insert(new TempEvidence(null, request,
                EvidenceType.RELATIONSHIP, "s", "c", null, null, Instant.now(), null, null, relationship, null, null, null,
                null)));
    }

    private long submitRelationship(String submissionId, String reasoning) {
        long proof = targetEvidence();
        return recorder.submit(request, submissionId, "submit_relationship", submissionId,
                () -> submissions.saveRelationship(request, batch, submissionId, "k" + root, "example", reasoning,
                        List.of(new RelationshipMember(target, "OWNER")), List.of(EvidenceRef.temporary(proof)))).resultId();
    }

    private void submitResult(String submissionId, long proof) {
        recorder.submit(request, submissionId, "submit_analysis_result", submissionId,
                () -> submissions.saveResult(result(submissionId), List.of(EvidenceRef.temporary(proof))));
    }

    private void submitReport(String submissionId, List<Long> ungrouped, List<Long> groups) {
        List<GroupingReportTarget> reviewed = groups.isEmpty()
                ? ungrouped.stream().map(id -> new GroupingReportTarget(id, true)).toList()
                : List.of(new GroupingReportTarget(target, false));
        recorder.submit(request, submissionId, "complete_grouping", submissionId, () -> submissions.saveReport(request, batch,
                submissionId, Instant.now(), reviewed, groups));
    }

    private TempAnalysisResult result(String submissionId) {
        return new TempAnalysisResult(null, request, batch, target, submissionId, submissionId, DecisionStatus.CANDIDATE, "f",
                "i", "s", Instant.now(), null, "h-t", "h-d", "h-c", null);
    }

    private static void assertClosed(Runnable write) {
        assertThatThrownBy(write::run).isInstanceOfSatisfying(SubmissionRejectedException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.REQUEST_CLOSED));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
