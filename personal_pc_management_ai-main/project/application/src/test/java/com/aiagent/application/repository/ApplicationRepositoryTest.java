package com.aiagent.application.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.model.*;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.core.testing.TestData;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** 테스트마다 새 요청과 대상을 만들어 같은 임시 DB 안에서 서로 간섭하지 않게 한다. */
@SpringBootTest
class ApplicationRepositoryTest {

    private static final Instant T1 = Instant.parse("2026-12-30T01:00:00Z");
    private static final Instant T2 = Instant.parse("2026-12-30T02:00:00Z");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("pc-agent.database.path", () -> tempDir.resolve("app.db"));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired RequestRepository requests;
    @Autowired RequestControlRepository control;
    @Autowired RequestCleanupRepository cleanup;
    @Autowired AnalysisBatchRepository batches;
    @Autowired RequestBudgetRepository budgets;
    @Autowired SubmissionReviewRepository reviews;
    @Autowired IdentifierRepository identifiers;
    @Autowired ConfirmedDataRepository confirmed;
    @Autowired ConfirmedMetadataRepository metadata;
    @Autowired ConfirmedResultRepository results;
    @Autowired ConfirmedEvidenceRepository evidence;
    @Autowired ConfirmedGroupRepository groups;
    @Autowired ConfirmedRelationshipRepository relationships;

    TestData data;
    long request;
    long target;

    @BeforeEach
    void setUp() {
        data = new TestData(jdbc);
        request = control.create("C:\\", 0, "{}", T1);
        target = data.confirmedTarget();
        data.allow(request, target);
    }

    @Test
    void 요청을_생성하면_ID가_발급되고_초기_상태로_저장된다() {
        long next = control.create("D:\\", 1024, "{\"limit\":1}", T1);

        assertThat(next).isGreaterThan(request);
        assertThat(requests.findById(next)).contains(new AnalysisRequest(next, "D:\\", 1024, RequestStatus.COLLECTING,
                T1, "{\"limit\":1}", 0, 0, null, null, CollectionStatus.NOT_STARTED));
        assertThat(requests.findById(999_999)).isEmpty();
    }

    @Test
    void 종료된_요청은_상태를_변경할_수_없다() {
        assertThat(control.updateStatus(request, RequestStatus.ANALYZING)).isTrue();
        assertThat(control.startNextGroupingRevision(request)).isTrue();
        assertThatThrownBy(() -> control.updateStatus(request, RequestStatus.ENDED)).isInstanceOf(IllegalArgumentException.class);
        assertThat(control.end(request, EndType.COMPLETE)).isTrue();

        assertThat(control.updateStatus(request, RequestStatus.GROUPING)).isFalse();
        assertThat(control.startNextGroupingRevision(request)).isFalse();
        assertThat(control.requestCancel(request, T2)).isFalse();
        AnalysisRequest saved = requests.findById(request).orElseThrow();
        assertThat(saved.status()).isEqualTo(RequestStatus.ENDED);
        assertThat(saved.groupingRevision()).isEqualTo(1);
        assertThat(saved.regroupCount()).isEqualTo(1);
        assertThat(saved.isOpen()).isFalse();
    }

    @Test
    void 최초_취소_시각을_유지하고_이후에는_종료만_허용한다() {
        assertThat(requests.isCancelRequested(request)).isFalse();

        assertThat(control.requestCancel(request, T1)).isTrue();
        assertThat(control.requestCancel(request, T2)).isFalse();

        assertThat(requests.isCancelRequested(request)).isTrue();
        assertThat(requests.findById(request).orElseThrow().cancelRequestedAt()).isEqualTo(T1);
        assertThat(requests.findById(request).orElseThrow().isOpen()).isFalse();
        assertThat(control.updateStatus(request, RequestStatus.GROUPING)).isFalse();
        assertThat(control.end(request, EndType.COMPLETE)).as("취소 요청된 요청은 확정할 수 없음").isFalse();
        assertThat(control.end(request, EndType.CANCEL)).isTrue();
    }

    /** 종료를 맡은 처리에서 다른 처리로 넘어갈 수 있는 경우는 확정하지 못한 COMPLETE를 FAIL이 넘겨받을 때뿐이다. */
    @Test
    void 종료는_한_처리만_맡고_실패_처리만_확정을_넘겨받는다() {
        var allowed = Map.of(EndType.COMPLETE, Set.of(EndType.FAIL), EndType.CANCEL, Set.of(EndType.CANCEL),
                EndType.FAIL, Set.of(EndType.FAIL));
        for (EndType first : EndType.values()) {
            for (EndType second : EndType.values()) {
                long id = data.request();
                assertThat(control.end(id, first)).isTrue();
                boolean taken = control.end(id, second);
                assertThat(taken).as(first + " -> " + second).isEqualTo(allowed.get(first).contains(second));
                assertThat(requests.findById(id).orElseThrow().endType()).isEqualTo(taken ? second : first);
            }
        }
    }

    @Test
    void 허용되지_않은_대상이_있으면_묶음_생성을_모두_취소한다() {
        long notAllowed = data.confirmedTarget();
        assertThatThrownBy(() -> batches.create(request, BatchStage.BATCH_ANALYSIS, 0, List.of(target, notAllowed)))
                .hasStackTraceContaining("FOREIGN KEY constraint failed");
        assertThat(batches.findAll(request)).isEmpty();

        long batch = batches.create(request, BatchStage.BATCH_ANALYSIS, 0, List.of(target));
        assertThat(batches.findTargetIds(request, batch)).containsExactly(target);
        assertThat(batches.start(request, batch, T1)).isTrue();
        assertThat(batches.start(request, batch, T2)).isFalse();
        assertThat(batches.finish(data.request(), batch, BatchStatus.FAILED, T2, "x")).isFalse();
        assertThat(batches.finish(request, batch, BatchStatus.SUCCEEDED, T2, null)).isTrue();
        assertThat(batches.findAll(request)).containsExactly(new AnalysisBatch(batch, request,
                BatchStage.BATCH_ANALYSIS, 0, BatchStatus.SUCCEEDED, T1, T2, null));
    }

    @Test
    void 예산은_사용량_0으로_생성된다() {
        budgets.create(request, BudgetScope.STAGE, "GROUPING", "SUBMIT", 5);

        assertThat(budgets.findAll(request)).containsExactly(
                new RequestBudget(request, "SUBMIT", 5, 0, BudgetScope.STAGE, "GROUPING"));
    }

    @Test
    void 요청의_모든_한도를_조회와_제출로_나누어_설정한다() {
        budgets.createAll(request, RequestLimits.DEFAULT);

        List<RequestBudget> all = budgets.findAll(request);
        assertThat(all).allMatch(b -> b.usedValue() == 0);
        for (String type : List.of(RequestBudget.QUERY, RequestBudget.SUBMIT)) {
            assertThat(all).filteredOn(b -> b.budgetType().equals(type)).extracting(RequestBudget::scopeId)
                    .containsExactlyInAnyOrder(Long.toString(request), "BATCH_ANALYSIS", "GROUPING", "REANALYSIS", "*", "*");
        }
        assertThat(all).extracting(RequestBudget::budgetType).contains(RequestBudget.INVALID_INPUT,
                RequestBudget.INVALID_SUBMISSION, RequestBudget.REJECTED_SEARCH, RequestBudget.EXPANSION);
    }

    @Test
    void 단계_한도의_합이_요청_한도를_넘거나_빠진_단계가_있으면_거부한다() {
        assertThatThrownBy(() -> new RequestLimits.Calls(10, Map.of(BatchStage.BATCH_ANALYSIS, 9L,
                BatchStage.GROUPING, 1L, BatchStage.REANALYSIS, 1L), 5, 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RequestLimits.Calls(10, Map.of(BatchStage.BATCH_ANALYSIS, 9L), 5, 5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 판단을_다시_저장하면_ID를_유지하고_내용과_근거를_대체한다() {
        long first = evidence.insert(confirmedEvidence(target));
        long second = evidence.insert(confirmedEvidence(target));
        assertThat(second).isGreaterThan(first);

        long id = results.save(result(DecisionStatus.CANDIDATE, 100L), List.of(first));
        assertThat(results.save(result(DecisionStatus.ON_HOLD, null), List.of(second))).isEqualTo(id);

        AnalysisResult saved = confirmed.findResult(request, target).orElseThrow();
        assertThat(saved.decisionStatus()).isEqualTo(DecisionStatus.ON_HOLD);
        assertThat(saved.estimatedReclaimableBytes()).isNull();
        assertThat(confirmed.findResultEvidence(request, target)).extracting(Evidence::id).containsExactly(second);
    }

    @Test
    void 판단_저장에_실패하면_이전_판단을_유지한다() {
        results.save(result(DecisionStatus.CANDIDATE, 0L), List.of());

        assertThatThrownBy(() -> results.save(result(DecisionStatus.ON_HOLD, null), List.of(999_999L)))
                .hasStackTraceContaining("FOREIGN KEY constraint failed");

        AnalysisResult saved = confirmed.findResult(request, target).orElseThrow();
        assertThat(saved.decisionStatus()).isEqualTo(DecisionStatus.CANDIDATE);
        assertThat(saved.estimatedReclaimableBytes()).isZero();
    }

    @Test
    void 유효성만_재확인하면_분석_당시_값은_유지한다() {
        results.save(result(DecisionStatus.CANDIDATE, 100L), List.of());

        assertThat(results.updateValidity(target, ResultValidity.NEEDS_REVIEW)).isTrue();
        assertThat(results.markRevalidated(target, "m2", "d2", "c2", T2, 50L)).isTrue();

        AnalysisResult saved = confirmed.findResult(request, target).orElseThrow();
        assertThat(saved.analyzedMetadataHash()).isEqualTo("m1");
        assertThat(saved.analyzedAt()).isEqualTo(T1);
        assertThat(saved.lastValidatedMetadataHash()).isEqualTo("m2");
        assertThat(saved.lastValidatedAt()).isEqualTo(T2);
        assertThat(saved.validityStatus()).isEqualTo(ResultValidity.VALID);
        assertThat(saved.estimatedReclaimableBytes()).isEqualTo(50);
    }

    @Test
    void 그룹_구성원을_변경해도_다른_구성원은_유지한다() {
        long program = data.confirmedProgram();
        long other = data.confirmedTarget();
        data.allow(request, other);
        long proof = evidence.insert(confirmedEvidence(target));
        groups.saveMember(new ProgramTarget(program, target, "r", LinkValidity.VALID),
                Set.of(ProgramTargetRole.CACHE, ProgramTargetRole.SHARED), List.of(proof));
        groups.saveMember(new ProgramTarget(program, other, "r", LinkValidity.VALID), Set.of(ProgramTargetRole.MAIN), List.of());

        groups.saveMember(new ProgramTarget(program, target, "r2", LinkValidity.VALID), Set.of(ProgramTargetRole.CONFIG), List.of());
        assertThat(jdbc.queryForList("SELECT relationship_type FROM program_target_role WHERE target_id = ?", String.class, target))
                .containsExactly("CONFIG");
        assertThat(groups.updateValidity(program, other, LinkValidity.NEEDS_REVIEW)).isTrue();
        assertThat(groups.deleteMember(program, target)).isTrue();

        assertThat(confirmed.findGroupMembers(request, program)).containsExactly(
                new ProgramTarget(program, other, "r", LinkValidity.NEEDS_REVIEW));
    }

    @Test
    void 같은_키의_관계는_ID를_유지하고_삭제해도_근거는_남긴다() {
        long proof = evidence.insert(confirmedEvidence(target));
        String key = "k" + target;
        long id = relationships.save(new Relationship(null, key, "example", "r", LinkValidity.VALID),
                List.of(new RelationshipMember(target, "OWNER"), new RelationshipMember(target, "CACHE")), List.of(proof));
        assertThat(relationships.save(new Relationship(null, key, "example", "r2", LinkValidity.VALID),
                List.of(new RelationshipMember(target, "OWNER")), List.of(proof))).isEqualTo(id);
        assertThat(confirmed.findRelationships(request, 10, 0)).extracting(Relationship::reasoning).containsExactly("r2");

        assertThat(relationships.updateValidity(id, LinkValidity.UNVERIFIED)).isTrue();
        assertThat(relationships.delete(id)).isTrue();
        assertThat(data.count("evidence", "id = ?", proof)).isEqualTo(1);
    }

    @Test
    void 사용하지_않는_근거만_삭제한다() {
        long used = evidence.insert(confirmedEvidence(target));
        long unused = evidence.insert(confirmedEvidence(target));
        results.save(result(DecisionStatus.CANDIDATE, null), List.of(used));
        assertThat(evidence.updateValidity(used, EvidenceValidity.CHANGED)).isTrue();

        evidence.deleteUnreferenced();

        assertThat(data.count("evidence", "id = ? AND validity_status = 'CHANGED'", used)).isEqualTo(1);
        assertThat(data.count("evidence", "id = ?", unused)).isZero();
    }

    @Test
    void 메타데이터를_다시_저장하면_대체하고_NULL을_유지한다() {
        metadata.saveTarget(targetMetadata(100L, CoverageStatus.COMPLETE));
        metadata.saveTarget(targetMetadata(null, CoverageStatus.PROTECTED_EXCLUDED));
        assertThat(confirmed.findTargetMetadata(request, target)).contains(targetMetadata(null, CoverageStatus.PROTECTED_EXCLUDED));

        assertThatThrownBy(() -> metadata.saveTarget(targetMetadata(1L, CoverageStatus.UNEXPECTED_MISSING)))
                .hasStackTraceContaining("CHECK constraint failed");

        long program = data.confirmedProgram();
        ProgramMetadata removed = new ProgramMetadata(program, null, null, InstallationStatus.REMOVED_CONFIRMED, T2, null);
        metadata.saveProgram(new ProgramMetadata(program, "1", "C:\\App", InstallationStatus.INSTALLED, T1, "HKCU\\APP"));
        metadata.saveProgram(removed);
        assertThat(confirmed.findProgramMetadata(program)).contains(removed);
    }

    @Test
    void 해당_요청이_등록한_임시_식별자만_승격한다() {
        long other = data.request();
        long own = data.provisionalTarget(request);
        long program = data.provisionalProgram(request);

        assertThat(identifiers.promoteTarget(other, own)).isFalse();
        assertThat(identifiers.linkParent(own, target)).isFalse();
        assertThat(identifiers.promoteTarget(request, own)).isTrue();
        assertThat(identifiers.linkParent(own, target)).isTrue();
        assertThat(identifiers.promoteProgram(other, program)).isFalse();
        assertThat(identifiers.promoteProgram(request, program)).isTrue();
        assertThat(data.count("target", "id = ? AND parent_id = ? AND registration_status = 'CONFIRMED'", own, target)).isEqualTo(1);
    }

    @Test
    void 삭제_처리는_하위_경로를_포함하고_비슷한_이름은_제외한다() {
        long root = path("E:\\50%_a", "CONFIRMED");
        path("E:\\50%_a\\child", "CONFIRMED");
        path("E:\\50%_a\\child\\deep", "CONFIRMED");
        long sibling = path("E:\\50%_ab", "CONFIRMED");
        long wildcard = path("E:\\50xxa\\child", "CONFIRMED");

        assertThat(identifiers.retireTargetTree(root)).isEqualTo(3);
        assertThat(identifiers.deleteRetiringTargets()).isEqualTo(3);
        assertThat(data.count("target", "id IN (?, ?)", sibling, wildcard)).isEqualTo(2);

        long drive = path("F:\\", "CONFIRMED");
        path("F:\\x", "CONFIRMED");
        assertThat(identifiers.retireTargetTree(drive)).isEqualTo(2);
        identifiers.deleteRetiringTargets();
    }

    @Test
    void 여러_Repository가_한_트랜잭션에서_함께_롤백된다() {
        long provisional = data.provisionalTarget(request);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            identifiers.promoteTarget(request, provisional);
            long proof = evidence.insert(confirmedEvidence(target));
            results.save(result(DecisionStatus.CANDIDATE, 1L), List.of(proof));
            cleanup.deleteRequest(request);
            throw new IllegalStateException("확정 실패");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(requests.findById(request)).isPresent();
        assertThat(confirmed.findResult(request, target)).isEmpty();
        assertThat(data.count("evidence", "source_target_id = ?", target)).isZero();
        assertThat(data.count("target", "id = ? AND registration_status = 'PROVISIONAL'", provisional)).isEqualTo(1);
    }

    @Test
    void 요청을_정리하면_해당_요청만_삭제하고_확정_데이터는_유지한다() {
        results.save(result(DecisionStatus.CANDIDATE, 1L), List.of());
        long other = data.request();
        data.allow(other, target);
        long provisional = data.provisionalTarget(request);
        data.allow(request, provisional);
        long batch = data.batch(request, provisional);
        budgets.create(request, BudgetScope.REQUEST, "1", "QUERY", 1);
        jdbc.update("INSERT INTO temp_evidence (request_id, type, source, content, collected_at, source_target_id)"
                + " VALUES (?, 'METADATA', 's', 'c', 't', ?)", request, provisional);
        jdbc.update("INSERT INTO temp_group (request_id, program_id, reasoning, grouping_revision, review_status, submission_id, batch_id)"
                + " VALUES (?, ?, 'r', 0, 'VALID', 's', ?)", request, data.provisionalProgram(request), batch);

        cleanup.deleteRequest(request);

        assertThat(requests.findById(request)).isEmpty();
        assertThat(data.count("target", "id = ?", provisional)).isZero();
        assertThat(data.count("program", "created_request_id = ?", request)).isZero();
        assertThat(confirmed.findResult(other, target)).isPresent();
        assertThat(jdbc.queryForList("PRAGMA foreign_key_check")).isEmpty();
    }

    @Test
    void 다른_요청의_제출은_검토_상태를_변경할_수_없다() {
        long other = data.request();
        long batch = data.batch(request, target);
        long group = jdbc.queryForObject("INSERT INTO temp_group (request_id, program_id, reasoning, grouping_revision,"
                + " review_status, submission_id, batch_id) VALUES (?, ?, 'r', 0, 'VALID', 'g', ?) RETURNING id",
                Long.class, request, data.confirmedProgram(), batch);
        long relationship = jdbc.queryForObject("INSERT INTO temp_relationship (request_id, relationship_type, reasoning,"
                + " grouping_revision, review_status, relationship_key, submission_id, batch_id)"
                + " VALUES (?, 'x', 'r', 0, 'VALID', 'k', 'r', ?) RETURNING id", Long.class, request, batch);
        long report = jdbc.queryForObject("INSERT INTO temp_grouping_report (request_id, submitted_at, grouping_revision,"
                + " validation_status, submission_id, batch_id) VALUES (?, 't', 0, 'PENDING', 'p', ?) RETURNING id",
                Long.class, request, batch);
        long result = jdbc.queryForObject("INSERT INTO temp_analysis_result (purpose, decision_status, confirmed_facts,"
                + " inference, analysis_scope, analyzed_at, review_status, submission_id, batch_id, request_id, target_id)"
                + " VALUES ('p', 'ON_HOLD', 'f', 'i', 's', 't', 'PENDING_VALIDATION', 'a', ?, ?, ?) RETURNING id",
                Long.class, batch, request, target);

        assertThat(reviews.updateGroup(other, group, SubmissionReviewStatus.SUPERSEDED)).isFalse();
        assertThat(reviews.updateGroup(request, group, SubmissionReviewStatus.SUPERSEDED)).isTrue();
        assertThat(reviews.updateRelationship(other, relationship, SubmissionReviewStatus.NEEDS_REVIEW)).isFalse();
        assertThat(reviews.updateRelationship(request, relationship, SubmissionReviewStatus.NEEDS_REVIEW)).isTrue();
        assertThat(reviews.updateReport(other, report, ReportValidationStatus.SUCCEEDED)).isFalse();
        assertThat(reviews.updateReport(request, report, ReportValidationStatus.SUCCEEDED)).isTrue();
        assertThat(reviews.updateResult(other, result, ResultReviewStatus.VALID)).isFalse();
        assertThat(reviews.updateResult(request, result, ResultReviewStatus.VALID)).isTrue();
    }

    private long path(String path, String status) {
        return jdbc.queryForObject("INSERT INTO target (name, type, registration_status, absolute_path)"
                + " VALUES ('n', 'DIRECTORY', ?, ?) RETURNING id", Long.class, status, path);
    }

    private Evidence confirmedEvidence(long sourceTarget) {
        return new Evidence(null, EvidenceType.METADATA, "s", "c", sourceTarget, null, null, T1, EvidenceValidity.VALID, null);
    }

    private AnalysisResult result(DecisionStatus decision, Long reclaimable) {
        return new AnalysisResult(null, target, "p", decision, "f", "i", "s", T1, "m1", "d1", "c1",
                ResultValidity.VALID, "m1", "d1", "c1", T1, reclaimable);
    }

    private TargetMetadata targetMetadata(Long size, CoverageStatus coverage) {
        return new TargetMetadata(target, null, ProtectionStatus.PROTECTED, T1, 0, null, null, size, null, coverage);
    }
}
