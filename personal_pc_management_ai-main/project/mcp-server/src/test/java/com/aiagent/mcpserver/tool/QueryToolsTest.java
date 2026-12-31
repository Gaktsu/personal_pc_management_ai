package com.aiagent.mcpserver.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import com.aiagent.core.model.*;
import com.aiagent.core.privacy.PersonalDataMasker;
import com.aiagent.core.program.InstalledProgramRecorder;
import com.aiagent.core.program.InstalledProgramScanner;
import com.aiagent.core.repository.*;
import com.aiagent.core.testing.FakeUninstallRegistry;
import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.repository.SubmissionRecorder;
import com.aiagent.mcpserver.repository.TempSubmissionRepository;
import com.aiagent.mcpserver.tool.AnalysisContextTool.*;
import com.aiagent.mcpserver.tool.InstalledProgramTool.ProgramInfo;
import com.aiagent.mcpserver.tool.InstalledProgramTool.ProgramsResult;
import com.aiagent.mcpserver.tool.TargetTools.*;
import com.aiagent.mcpserver.tool.ToolResponse.Status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 임시 DB와 임시 디렉토리로 조회 도구의 결과와 안전 정책을 검증한다. 실제 레지스트리는 읽지 않는다. */
@SpringBootTest
class QueryToolsTest {

    private static final Instant NOW = Instant.parse("2026-12-30T01:00:00Z");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        Path path = tempDir.resolve("tools.db");
        TestDatabase.create(path);
        registry.add("pc-agent.database.path", () -> path);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired SubmissionRecorder recorder;
    @Autowired RequestRepository requests;
    @Autowired BudgetUsageRepository budgets;
    @Autowired TargetAccess access;
    @Autowired TargetRepository targets;
    @Autowired RequestTargetRepository requestTargets;
    @Autowired ConfirmedDataRepository confirmed;
    @Autowired ObservationRepository observations;
    @Autowired ProgramRepository programs;
    @Autowired InstalledProgramRecorder programRecorder;
    @Autowired TempSubmissionQueryRepository queries;
    @Autowired TempSubmissionRepository submissions;
    @Autowired TempEvidenceRepository evidence;
    @Autowired EvidenceWriter evidenceWriter;

    private final PersonalDataMasker masker = new PersonalDataMasker(List.of("gildong"));
    private final FakeUninstallRegistry registry = new FakeUninstallRegistry();

    @TempDir
    Path files;

    TestData data;
    Path root;
    long request;
    long batch;
    long rootId;
    TargetTools tools;
    InstalledProgramTool programTool;
    AnalysisContextTool contextTool;

    @BeforeEach
    void setUp() throws IOException {
        data = new TestData(jdbc);
        root = Files.createDirectory(files.toRealPath().resolve("root"));
        request = newRequest(root.toString());
        rootId = target(request, null, root, TargetType.DIRECTORY, 100L, CoverageStatus.COMPLETE);
        batch = data.batch(request);
        data.limits(request, 100);
        useTools(request);
    }

    // ---- 정상 조회 ----

    @Test
    void 메타데이터와_허용된_상위_ID와_근거를_반환한다() throws IOException {
        long file = file("setup.iso", 40L, CoverageStatus.COMPLETE);

        ToolResponse<MetadataResult> response = tools.getMetadata(List.of(file, rootId));

        assertThat(response.status()).isEqualTo(Status.SUCCESS);
        TargetInfo info = response.data().targets().getFirst();
        assertThat(info.name()).isEqualTo("setup.iso");
        assertThat(info.type()).isEqualTo(TargetType.FILE);
        assertThat(info.sizeBytes()).isEqualTo(40);
        assertThat(info.sizeIncomplete()).isFalse();
        assertThat(info.modifiedAt()).isEqualTo(NOW);
        assertThat(info.parentId()).isEqualTo(rootId);
        TempEvidence saved = evidence.find(request, Long.parseLong(info.evidenceId().substring(2))).orElseThrow();
        assertThat(saved.sourceTargetId()).isEqualTo(file);
        assertThat(List.of(saved.sourceMetadataHash(), saved.sourceDirectHash(), saved.sourceCoverageHash()))
                .containsExactly("m", "d", "c");
        assertThat(saved.content()).contains("40").doesNotContain("setup.iso", "Users");
    }

    @Test
    void 같은_조회를_반복해도_근거가_늘어나지_않는다() {
        String first = tools.getMetadata(List.of(rootId)).data().targets().getFirst().evidenceId();

        assertThat(tools.getMetadata(List.of(rootId, rootId)).data().targets()).hasSize(1)
                .first().extracting(TargetInfo::evidenceId).isEqualTo(first);
        assertThat(data.count("temp_evidence", "request_id = ?", request)).isEqualTo(1);
    }

    @Test
    void 일부만_실패하면_나머지를_반환하고_모두_실패하면_FAILED이다() {
        ToolResponse<MetadataResult> partial = tools.getMetadata(List.of(rootId, 999_999L));
        assertThat(partial.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(partial.data().targets()).extracting(TargetInfo::status).containsExactly(Status.SUCCESS, Status.FAILED);

        ToolResponse<MetadataResult> failed = tools.getMetadata(List.of(999_999L));
        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.error().code()).isEqualTo(ToolErrorCode.ALL_FAILED);
    }

    @Test
    void 일부만_합산했거나_모르는_용량은_불완전하다고_표시한다() throws IOException {
        long partial = file("partial", 5L, CoverageStatus.UNEXPECTED_MISSING);
        long unknown = file("unknown", null, CoverageStatus.UNEXPECTED_MISSING);

        ToolResponse<MetadataResult> response = tools.getMetadata(List.of(partial, unknown));

        assertThat(response.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(response.data().targets()).allMatch(TargetInfo::sizeIncomplete);
        assertThat(response.data().targets().getLast().sizeBytes()).isNull();
    }

    @Test
    void 하위_항목을_용량이_큰_순서로_나누어_조회한다() throws IOException {
        long small = file("small", 1L, CoverageStatus.COMPLETE);
        long unknown = file("unknown", null, CoverageStatus.UNEXPECTED_MISSING);
        long big = file("big", 9L, CoverageStatus.COMPLETE);

        ChildrenResult first = tools.listChildren(rootId, null, 2).data();
        ToolResponse<ChildrenResult> second = tools.listChildren(rootId, 2, 2);

        assertThat(first.children()).extracting(ChildInfo::targetId).containsExactly(big, small);
        assertThat(first.page().hasNext()).isTrue();
        assertThat(first.evidenceId()).startsWith("T-");
        assertThat(second.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(second.data().children()).extracting(ChildInfo::targetId).containsExactly(unknown);
        assertThat(second.data().page().hasNext()).isFalse();
    }

    @Test
    void 설치_프로그램을_검색하고_같은_요청에서는_다시_읽지_않는다() {
        registry.install(ProgramSource.HKLM_64, "A", "Alpha 100%", "1.0", "C:\\Users\\someone\\Alpha");
        registry.install(ProgramSource.HKCU, "B", "Beta", null, null);

        ToolResponse<ProgramsResult> all = programTool.getInstalledPrograms(null, null, 1);
        registry.clear();
        ToolResponse<ProgramsResult> found = programTool.getInstalledPrograms("alpha 100%", null, null);

        assertThat(all.status()).isEqualTo(Status.SUCCESS);
        assertThat(all.data().page().hasNext()).isTrue();
        assertThat(found.data().programs()).singleElement().satisfies(p -> {
            assertThat(p.version()).isEqualTo("1.0");
            assertThat(p.maskedInstallLocation()).isEqualTo("C:\\Users\\<USER>\\Alpha");
            assertThat(p.installationStatus()).isEqualTo(InstallationStatus.INSTALLED);
            assertThat(p.evidenceId()).startsWith("T-");
        });
        assertThat(programTool.getInstalledPrograms("%", null, null).data().programs())
                .extracting(ProgramInfo::name).containsExactly("Alpha 100%");
    }

    @Test
    void 읽지_못한_설치_목록이_있으면_불완전하다고_표시한다() {
        registry.fail(ProgramSource.HKLM_32, "WIN32_5");

        ToolResponse<ProgramsResult> response = programTool.getInstalledPrograms(null, null, null);

        assertThat(response.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(response.data().incompleteSources()).containsExactly(ProgramSource.HKLM_32);
    }

    @Test
    void 임시_정보와_이전_확정_정보를_구분해_조회한다() throws IOException {
        long a = file("a", 1L, CoverageStatus.COMPLETE);
        long outsider = data.confirmedTarget();
        long batch = jdbc.queryForObject("SELECT id FROM analysis_batch WHERE request_id = ?", Long.class, request);
        jdbc.update("INSERT INTO analysis_batch_target VALUES (?, ?, ?)", request, batch, a);
        long proof = data.confirmedEvidence(a);
        long previousRelationship = data.confirmedRelationship(a);
        jdbc.update("INSERT INTO relationship_target VALUES (?, ?, 'OWNER')", previousRelationship, outsider);
        long program = data.confirmedProgram();
        recorder.writeWhileOpen(request, () -> {
            submissions.saveResult(new TempAnalysisResult(null, request, batch, a, "s1", "p", DecisionStatus.ON_HOLD,
                    "C:\\Users\\someone\\x", "i", "s", NOW, null, null, null, null, null), List.of(EvidenceRef.confirmed(proof)));
            submissions.saveRelationship(request, batch, "s2", "key", "example", "reason",
                    List.of(new RelationshipMember(a, "OWNER"), new RelationshipMember(rootId, "USER")),
                    List.of(EvidenceRef.confirmed(proof)));
            submissions.saveGroup(request, batch, "s3", program, "r",
                    List.of(new TempGroupMember(a, true, Set.of(ProgramTargetRole.CACHE))), List.of());
            return null;
        });

        assertThat(items(InfoType.REVIEW_TARGETS, null, ReviewTarget.class)).extracting(ReviewTarget::targetId)
                .containsExactly(a);
        ResultInfo result = items(InfoType.RESULTS, a, ResultInfo.class).getFirst();
        assertThat(result.confirmedFacts()).isEqualTo("C:\\Users\\<USER>\\x");
        assertThat(result.evidenceIds()).containsExactly("C-" + proof);
        assertThat(items(InfoType.RESULTS, rootId, ResultInfo.class)).isEmpty();
        assertThat(items(InfoType.RELATIONSHIPS, rootId, RelationshipInfo.class)).singleElement()
                .satisfies(r -> assertThat(r.members()).extracting(Member::targetId).containsExactlyInAnyOrder(a, rootId));
        assertThat(contextTool.getAnalysisContext(InfoType.GROUPS, a, program, null, null).data().items()).hasSize(1);
        assertThat(items(InfoType.PREVIOUS_RELATIONSHIPS, a, RelationshipInfo.class)).singleElement()
                .satisfies(r -> assertThat(r.members()).extracting(Member::targetId).containsExactly(a));
        assertThat(items(InfoType.PREVIOUS_EVIDENCE, null, EvidenceInfo.class)).extracting(EvidenceInfo::evidenceId)
                .containsExactly("C-" + proof);
        assertThat(items(InfoType.PREVIOUS_RESULTS, null, ResultInfo.class)).isEmpty();
        assertThat(items(InfoType.PREVIOUS_GROUPS, null, GroupInfo.class)).isEmpty();
        assertThat(items(InfoType.EVIDENCE, null, EvidenceInfo.class)).isEmpty();
        assertThat(contextTool.getAnalysisContext(InfoType.RESULTS, null, null, null, null).data().origin())
                .isEqualTo(Origin.CURRENT);
        assertThat(contextTool.getAnalysisContext(InfoType.PREVIOUS_RESULTS, null, null, null, null).data().origin())
                .isEqualTo(Origin.PREVIOUS);
    }

    @Test
    void 이전_확정_판단과_그룹을_조회한다() throws IOException {
        long a = file("a", 1L, CoverageStatus.COMPLETE);
        jdbc.update("""
                INSERT INTO analysis_result (target_id, purpose, decision_status, confirmed_facts, inference, analysis_scope,
                    analyzed_at, validity_status) VALUES (?, 'p', 'ON_HOLD', 'f', 'i', 's', '2026-12-01T00:00:00Z', ?)""",
                a, ResultValidity.values()[0].name());
        long program = data.confirmedProgram();
        jdbc.update("INSERT INTO program_target VALUES (?, ?, 'gildong의 캐시', 'VALID')", program, a);
        jdbc.update("INSERT INTO program_target VALUES (?, ?, 'r', 'VALID')", program, data.confirmedTarget());

        assertThat(items(InfoType.PREVIOUS_RESULTS, null, ResultInfo.class)).extracting(ResultInfo::targetId)
                .containsExactly(a);
        assertThat(items(InfoType.PREVIOUS_RESULTS, a, ResultInfo.class)).hasSize(1);
        assertThat(items(InfoType.PREVIOUS_GROUPS, a, GroupInfo.class)).singleElement().satisfies(g -> {
            assertThat(g.programId()).isEqualTo(program);
            assertThat(g.members()).extracting(Member::reasoning).containsExactly("<USER>의 캐시");
        });
    }

    // ---- 접근 차단 ----

    @Test
    void 다른_요청의_대상은_존재하지_않는_ID와_똑같이_거부한다() {
        long other = newRequest(root.toString());
        long foreign = data.provisionalTarget(other);
        data.allow(other, foreign);
        long foreignProgram = data.provisionalProgram(other);

        ToolError denied = tools.getMetadata(List.of(foreign)).data().targets().getFirst().error();

        assertThat(denied.code()).isEqualTo(ToolErrorCode.NOT_ALLOWED);
        assertThat(denied).isEqualTo(tools.getMetadata(List.of(999_999L)).data().targets().getFirst().error());
        assertFailed(tools.listChildren(foreign, null, null), ToolErrorCode.NOT_ALLOWED);
        assertFailed(contextTool.getAnalysisContext(InfoType.EVIDENCE, foreign, null, null, null),
                ToolErrorCode.NOT_ALLOWED);
        assertFailed(contextTool.getAnalysisContext(InfoType.EVIDENCE, null, foreignProgram, null, null),
                ToolErrorCode.NOT_ALLOWED);
    }

    @Test
    void 다른_요청의_임시_정보는_목록에_나오지_않는다() {
        long other = newRequest(root.toString());
        evidence.insert(new TempEvidence(null, other, EvidenceType.EXTERNAL_SEARCH, "s", "c", null, null, NOW, null, null,
                null, null, null, null, null));

        assertThat(items(InfoType.EVIDENCE, null, EvidenceInfo.class)).isEmpty();
    }

    @Test
    void 허용_목록에_있어도_범위_밖의_경로는_거부하고_상위_ID로도_제공하지_않는다() throws IOException {
        long outside = target(request, null, Files.createDirectory(root.resolveSibling("root2")), TargetType.DIRECTORY, 1L,
                CoverageStatus.COMPLETE);
        long parent = target(request, null, root.getParent(), TargetType.DIRECTORY, 1L, CoverageStatus.COMPLETE);
        jdbc.update("UPDATE target SET parent_id = ? WHERE id = ?", parent, rootId);

        assertItemError(outside, ToolErrorCode.OUT_OF_SCOPE);
        assertFailed(tools.listChildren(parent, null, null), ToolErrorCode.OUT_OF_SCOPE);
        assertThat(tools.getMetadata(List.of(rootId)).data().targets().getFirst().parentId()).isNull();
    }

    @Test
    void 승인된_확장_대상은_범위_밖임을_표시하고_그_경로만_허용한다() throws IOException {
        long approved = target(request, null, Files.createDirectory(root.resolveSibling("approved")), TargetType.DIRECTORY,
                1L, CoverageStatus.COMPLETE);
        jdbc.update("UPDATE request_target SET scope_type = 'APPROVED_EXPANSION' WHERE target_id = ?", approved);

        TargetInfo info = tools.getMetadata(List.of(approved)).data().targets().getFirst();

        assertThat(info.status()).isEqualTo(Status.SUCCESS);
        assertThat(info.outsideInitialScope()).isTrue();
    }

    /** 저장된 분류가 GENERAL이고 확장까지 승인되었더라도 고정 규칙을 우회할 수 없다. */
    @Test
    void 저장된_분류와_관계없이_시스템_보호_대상을_거부한다() {
        long drive = newRequest("C:\\");
        batch = data.batch(drive);
        data.limits(drive, 100);
        useTools(drive);
        long driveId = target(drive, null, Path.of("C:\\"), TargetType.DIRECTORY, 1L, CoverageStatus.COMPLETE);
        long windows = target(drive, driveId, Path.of("C:\\Windows\\System32"), TargetType.DIRECTORY, 1L,
                CoverageStatus.COMPLETE);

        assertItemError(windows, ToolErrorCode.PROTECTED);
        assertFailed(tools.listChildren(windows, null, null), ToolErrorCode.PROTECTED);
        ChildrenResult children = tools.listChildren(driveId, null, null).data();
        assertThat(children.children()).isEmpty();
        assertThat(children.excludedCount()).isEqualTo(1);
        jdbc.update("UPDATE request_target SET scope_type = 'APPROVED_EXPANSION' WHERE target_id = ?", windows);
        assertItemError(windows, ToolErrorCode.PROTECTED);
    }

    @Test
    void 저장된_분류가_보호_대상이면_규칙과_다르더라도_거부한다() throws IOException {
        long target = file("x", 1L, CoverageStatus.COMPLETE);
        jdbc.update("UPDATE temp_target_metadata SET protection_status = 'PROTECTED' WHERE target_id = ?", target);

        assertItemError(target, ToolErrorCode.PROTECTED);
    }

    @Test
    void 수집한_뒤_사라졌거나_링크로_바뀐_경로를_거부한다() throws Exception {
        long deleted = file("deleted", 1L, CoverageStatus.COMPLETE);
        Files.delete(root.resolve("deleted"));
        Path directory = Files.createDirectory(root.resolve("dir"));
        long replaced = target(request, rootId, directory, TargetType.DIRECTORY, 1L, CoverageStatus.COMPLETE);
        long below = target(request, replaced, directory.resolve("System32"), TargetType.DIRECTORY, 1L,
                CoverageStatus.COMPLETE);
        Files.delete(directory);
        Path outside = Files.createDirectories(root.resolveSibling("outside").resolve("System32")).getParent();
        assertThat(new ProcessBuilder("cmd", "/c", "mklink", "/J", directory.toString(), outside.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()).isZero();
        try {
            assertItemError(deleted, ToolErrorCode.PATH_CHANGED);
            assertItemError(replaced, ToolErrorCode.PATH_CHANGED);
            assertItemError(below, ToolErrorCode.PATH_CHANGED);
            assertFailed(tools.listChildren(replaced, null, null), ToolErrorCode.PATH_CHANGED);
        } finally {
            Files.delete(directory);
        }
    }

    // ---- 요청 상태와 한도 ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {"status = 'COLLECTING' | REQUEST_NOT_READY",
            "status = 'ENDED' | REQUEST_CLOSED", "cancel_requested_at = '2026-12-30T02:00:00Z' | REQUEST_CLOSED"})
    void 수집_중이거나_종료_취소된_요청은_모든_도구를_거부하고_횟수도_쓰지_않는다(String change, ToolErrorCode expected) {
        jdbc.update("UPDATE analysis_request SET " + change + " WHERE id = ?", request);

        assertFailed(tools.getMetadata(List.of(rootId)), expected);
        assertFailed(tools.listChildren(rootId, null, null), expected);
        assertFailed(programTool.getInstalledPrograms(null, null, null), expected);
        assertFailed(contextTool.getAnalysisContext(InfoType.RESULTS, null, null, null, null), expected);
        assertThat(used()).isZero();
        assertThat(data.count("temp_evidence", "request_id = ?", request)).isZero();
    }

    @Test
    void 존재하지_않는_요청으로_실행하면_거부한다() {
        useTools(999_999);

        assertFailed(tools.getMetadata(List.of(rootId)), ToolErrorCode.REQUEST_NOT_FOUND);
    }

    @Test
    void 한도를_넘으면_서버를_다시_시작해도_거부한다() {
        jdbc.update("UPDATE request_budget SET limit_value = 2 WHERE request_id = ? AND scope_type = 'REQUEST' AND budget_type = 'QUERY'", request);

        tools.getMetadata(List.of(rootId));
        assertFailed(tools.getMetadata(List.of()), ToolErrorCode.INVALID_INPUT);

        assertThat(used()).isEqualTo(2);
        assertFailed(tools.getMetadata(List.of(rootId)), ToolErrorCode.BUDGET_EXCEEDED);
        useTools(request);
        assertFailed(contextTool.getAnalysisContext(InfoType.RESULTS, null, null, null, null),
                ToolErrorCode.BUDGET_EXCEEDED);
        assertThat(used()).isEqualTo(2);
    }

    @Test
    void 한도가_설정되지_않은_요청은_조회할_수_없다() {
        jdbc.update("DELETE FROM request_budget WHERE request_id = ?", request);

        assertFailed(tools.getMetadata(List.of(rootId)), ToolErrorCode.BUDGET_EXCEEDED);
    }

    @Test
    void 허용_개수를_넘거나_잘못된_입력을_거부한다() throws IOException {
        assertFailed(tools.getMetadata(null), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.getMetadata(Collections.singletonList(null)), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.getMetadata(LongStream.rangeClosed(1, 21).boxed().toList()), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.listChildren(null, null, null), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.listChildren(rootId, 0, null), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.listChildren(rootId, null, 51), ToolErrorCode.INVALID_INPUT);
        assertFailed(tools.listChildren(file("f", 1L, CoverageStatus.COMPLETE), null, null), ToolErrorCode.INVALID_INPUT);
        assertFailed(programTool.getInstalledPrograms("x".repeat(101), null, null), ToolErrorCode.INVALID_INPUT);
        assertFailed(contextTool.getAnalysisContext(null, null, null, null, null), ToolErrorCode.INVALID_INPUT);
        assertFailed(contextTool.getAnalysisContext(InfoType.RESULTS, null, 1L, null, null), ToolErrorCode.INVALID_INPUT);
    }

    // ---- 마스킹 ----

    @Test
    void 이름과_경로와_제출된_문장의_개인정보를_가린다() throws IOException {
        long folder = file("gildong a.b@example.com", 1L, CoverageStatus.COMPLETE);
        evidence.insert(new TempEvidence(null, request, EvidenceType.EXTERNAL_SEARCH, "C:\\Users\\someone\\s",
                "gildong: C:\\Users\\someone\\c", null, null, NOW, null, null, null, null, null, null, null));

        TargetInfo info = tools.getMetadata(List.of(folder)).data().targets().getFirst();
        assertThat(info.name()).isEqualTo("<USER> <EMAIL>");
        assertThat(info.maskedPath()).endsWith("\\root\\<USER> <EMAIL>");
        assertThat(tools.listChildren(rootId, null, null).data().children()).extracting(ChildInfo::name)
                .containsExactly("<USER> <EMAIL>");
        assertThat(items(InfoType.EVIDENCE, null, EvidenceInfo.class)).filteredOn(e -> e.type() == EvidenceType.EXTERNAL_SEARCH)
                .singleElement().satisfies(e -> {
                    assertThat(e.source()).isEqualTo("C:\\Users\\<USER>\\s");
                    assertThat(e.content()).isEqualTo("<USER>: C:\\Users\\<USER>\\c");
                });
    }

    // ---- 준비 ----

    private long newRequest(String rootPath) {
        long id = data.request();
        jdbc.update("UPDATE analysis_request SET root_path = ? WHERE id = ?", rootPath, id);
        return id;
    }

    /** 서버 프로세스를 새로 실행한 것처럼 도구를 다시 만든다. */
    private void useTools(long requestId) {
        ToolGuard guard = new ToolGuard(requestId, batch, recorder, requests, budgets, masker);
        tools = new TargetTools(guard, access, targets, confirmed, evidenceWriter, masker);
        programTool = new InstalledProgramTool(guard, new InstalledProgramScanner(registry), programRecorder, programs,
                observations, evidenceWriter, masker);
        contextTool = new AnalysisContextTool(guard, access, requestTargets, programs, queries, evidence, confirmed, masker);
    }

    private long file(String name, Long size, CoverageStatus coverage) throws IOException {
        return target(request, rootId, Files.createFile(root.resolve(name)), TargetType.FILE, size, coverage);
    }

    private long target(long requestId, Long parentId, Path path, TargetType type, Long size, CoverageStatus coverage) {
        String name = path.getFileName() == null ? path.toString() : path.getFileName().toString();
        long id = targets.insertProvisional(requestId, parentId, name, type, path.toString());
        requestTargets.add(requestId, id, RequestScope.INITIAL);
        ScanStatus scan = coverage == CoverageStatus.COMPLETE ? ScanStatus.SUCCESS : ScanStatus.PARTIAL_SUCCESS;
        observations.saveTarget(new TargetObservation(requestId, id, NOW, ProtectionStatus.GENERAL, NOW, coverage, 0, "c",
                "m", size, "d", scan, ChangeStatus.NEW_OBSERVATION, 0, false, null));
        return id;
    }

    private <T> List<T> items(InfoType type, Long targetId, Class<T> itemType) {
        ToolResponse<ContextResult> response = contextTool.getAnalysisContext(type, targetId, null, null, null);
        assertThat(response.status()).as(String.valueOf(response.error())).isEqualTo(Status.SUCCESS);
        return response.data().items().stream().map(itemType::cast).toList();
    }

    private long used() {
        return jdbc.queryForObject("SELECT used_value FROM request_budget WHERE request_id = ? AND scope_type = 'REQUEST'"
                + " AND budget_type = 'QUERY'", Long.class, request);
    }

    private void assertItemError(long targetId, ToolErrorCode code) {
        TargetInfo info = tools.getMetadata(List.of(targetId)).data().targets().getFirst();
        assertThat(info.error().code()).isEqualTo(code);
        assertThat(info.maskedPath()).isNull();
    }

    private static void assertFailed(ToolResponse<?> response, ToolErrorCode code) {
        assertThat(response.status()).isEqualTo(Status.FAILED);
        assertThat(response.error().code()).isEqualTo(code);
        assertThat(response.data()).isNull();
    }
}
