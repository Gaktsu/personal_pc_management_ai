package com.aiagent.application.finalization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.aiagent.application.finalization.RequestResultView.Completion;
import com.aiagent.application.finalization.RequestResultView.Storage;
import com.aiagent.application.repository.RequestBudgetRepository;
import com.aiagent.application.repository.RequestLimits;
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
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 MCP 서버의 컨텍스트와 제출 코드를 같은 DB 파일에 연결해 확정과의 연동을 검증한다. */
class McpSubmissionIntegrationTest extends FinalizationTestSupport {

    private static ConfigurableApplicationContext mcp;

    SubmissionRecorder recorder;
    TempSubmissionRepository submissions;
    TempEvidenceRepository evidence;
    long target;

    @BeforeAll
    static void startMcpServer() {
        mcp = startServer(1, 1);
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

    /** 실제 도구를 JSON으로 호출해 제출하고 application이 확정한다. 한도도 application이 설정한 값을 사용한다. */
    @Test
    void 도구로_제출한_판단과_관계와_그룹을_application이_확정한다() {
        new RequestBudgetRepository(jdbc).createAll(request, RequestLimits.DEFAULT);
        long related = confirmed("\\b");
        observe(related, "h", 7);
        assign(related, "PENDING");
        jdbc.update("UPDATE request_target SET analysis_status = 'PENDING' WHERE request_id = ?", request);
        long program = data.confirmedProgram();
        jdbc.update("INSERT INTO temp_program_observation (request_id, program_id, installation_status, collected_at)"
                + " VALUES (?, ?, 'INSTALLED', ?)", request, program, Instant.now().toString());
        long programEvidence = recorder.writeWhileOpen(request, () -> evidence.insert(new TempEvidence(null, request,
                EvidenceType.INSTALLED_PROGRAM, "s", "c", program, "content", Instant.now(), null, null, null, null, null,
                null, null)));
        JsonNode relationship;
        try (var server = startServer(request, batch)) {
            relationship = call(server, "submit_relationship", """
                    {"submissionId": "r1", "relationshipType": "CACHE_OF", "reasoning": "이유", "evidenceIds": ["T-%d", "T-%d"],
                     "members": [{"targetId": %d, "role": "OWNER"}, {"targetId": %d, "role": "CACHE"}]}"""
                    .formatted(targetEvidence(), programEvidence, target, related));
            for (long id : List.of(target, related)) {
                call(server, "submit_analysis_result", """
                        {"submissionId": "s%d", "targetId": %d, "decision": "CANDIDATE", "purpose": "용도",
                         "confirmedFacts": "사실", "inference": "추론", "analysisScope": "범위", "evidenceIds": [%s, "T-%d"]}"""
                        .formatted(id, id, relationship.at("/data/evidenceId"), targetEvidence(id)));
            }
        }
        // 묶음마다 서버를 새로 실행한다.
        long grouping = data.nextStage(request, "GROUPING", "GROUPING");
        try (var server = startServer(request, grouping)) {
            JsonNode group = call(server, "submit_group", """
                    {"submissionId": "g1", "programId": %d, "reasoning": "이유", "evidenceIds": [%s, "T-%d"], "reanalysisTargetIds": [],
                     "members": [{"targetId": %d, "roles": ["CACHE"]}]}"""
                    .formatted(program, relationship.at("/data/evidenceId"), programEvidence, related));
            call(server, "complete_grouping", """
                    {"submissionId": "p1", "reviewedTargetIds": [%d, %d], "ungroupedTargetIds": [%d], "groupIds": [%s]}"""
                    .formatted(target, related, target, group.at("/data/id")));
        }
        assertThat(data.count("analysis_result", "target_id IN (?, ?)", target, related)).as("제출만으로는 확정되지 않는다").isZero();

        RequestResultView view = complete();

        assertThat(view.completion()).isEqualTo(Completion.COMPLETED);
        assertThat(view.storage()).isEqualTo(Storage.SAVED);
        assertThat(resultOf(related).get("inference")).isEqualTo("추론");
        assertThat(data.count("relationship_target", "target_id IN (?, ?)", target, related)).isEqualTo(2);
        assertThat(data.count("program_target", "program_id = ? AND target_id = ?", program, related)).isEqualTo(1);
        assertThat(temporaryRows()).isZero();
    }

    private static JsonNode call(ConfigurableApplicationContext server, String tool, String input) {
        String output = Arrays.stream(server.getBean("tools", ToolCallbackProvider.class).getToolCallbacks())
                .filter(callback -> callback.getToolDefinition().name().equals(tool)).findFirst().orElseThrow().call(input);
        JsonNode response = JsonMapper.shared().readTree(output);
        assertThat(response.get("status").asString()).as(tool + ": " + output).isEqualTo("SUCCESS");
        return response;
    }

    private static ConfigurableApplicationContext startServer(long requestId, long batchId) {
        // 테스트 classpath에는 Flyway가 함께 있으므로, 실제 MCP 서버처럼 마이그레이션하지 않도록 끈다.
        return new SpringApplicationBuilder(McpServerApplication.class).web(WebApplicationType.NONE).run(
                "--pc-agent.database.path=" + tempDir.resolve("finalization.db"),
                "--pc-agent.database.create-if-missing=false", "--spring.flyway.enabled=false",
                "--spring.ai.mcp.server.stdio=false", "--pc-agent.mcp.request-id=" + requestId,
                "--pc-agent.mcp.batch-id=" + batchId);
    }

    private RequestResultView complete() {
        return service.complete(request, FinalizationInput.NONE);
    }

    private long targetEvidence() {
        return targetEvidence(target);
    }

    private long targetEvidence(long id) {
        return recorder.writeWhileOpen(request, () -> evidence.insert(new TempEvidence(null, request, EvidenceType.METADATA,
                "s", "c", null, "content", Instant.now(), id, null, null, "h-t", "h-d", "h-c", null)));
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
