package com.aiagent.mcpserver.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.aiagent.core.model.*;
import com.aiagent.core.privacy.PersonalDataMasker;
import com.aiagent.core.program.InstalledProgramRecorder;
import com.aiagent.core.program.InstalledProgramScanner;
import com.aiagent.core.program.KnownLocation;
import com.aiagent.core.program.ProgramLocations;
import com.aiagent.core.repository.*;
import com.aiagent.core.testing.FakeUninstallRegistry;
import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.repository.SubmissionRecorder;
import com.aiagent.mcpserver.tool.ExpansionAssigner.Assignment;
import com.aiagent.mcpserver.tool.RelatedPathTool.*;
import com.aiagent.mcpserver.tool.TargetTools.ChildrenResult;
import com.aiagent.mcpserver.tool.TargetTools.MetadataResult;
import com.aiagent.mcpserver.tool.TargetTools.TargetInfo;
import com.aiagent.mcpserver.tool.ToolResponse.Status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 관련 경로 탐색과 범위 확장, 호출 한도, 시간 제한, 취소를 임시 DB와 임시 디렉토리로 검증한다. */
@SpringBootTest
class RelatedPathToolTest {

    private static final Instant NOW = Instant.parse("2026-12-30T01:00:00Z");
    private static final Duration LONG = Duration.ofSeconds(30);

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        Path path = tempDir.resolve("related.db");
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
    @Autowired TempEvidenceRepository evidence;
    @Autowired EvidenceWriter evidenceWriter;
    @Autowired ExpansionAssigner assigner;

    private final PersonalDataMasker masker = new PersonalDataMasker(List.of("gildong"));
    private final FakeUninstallRegistry registry = new FakeUninstallRegistry();

    @TempDir
    Path temp;

    TestData data;
    Path programFiles;
    Path local;
    Path roaming;
    Path install;
    Path root;
    long request;
    long rootId;
    long programId;
    ProgramLocations locations;
    ToolGuard guard;
    TargetTools targetTools;
    RelatedPathCollector collector;
    RelatedPathTool tool;

    @BeforeEach
    void setUp() throws IOException {
        data = new TestData(jdbc);
        Path files = temp.toRealPath();
        Path home = files.resolve("Users\\gildong");
        programFiles = Files.createDirectories(files.resolve("Program Files"));
        local = Files.createDirectories(home.resolve("AppData\\Local"));
        roaming = Files.createDirectories(home.resolve("AppData\\Roaming"));
        install = Files.createDirectories(programFiles.resolve("Acme Editor"));
        Files.write(install.resolve("editor.exe"), new byte[100]);
        root = Files.createDirectories(local.resolve("Acme Editor"));

        request = data.request();
        jdbc.update("UPDATE analysis_request SET root_path = ? WHERE id = ?", root.toString(), request);
        rootId = initial(null, root);
        long batch = data.batch(request);
        data.limits(request, 100);

        locations = new ProgramLocations(Map.of(KnownLocation.PROGRAM_FILES, programFiles,
                KnownLocation.LOCAL_APP_DATA, local, KnownLocation.ROAMING_APP_DATA, roaming), home);
        startSession(batch);
        programId = install("Acme Editor 3.2 (x64)", install.toString());
    }

    /** 묶음마다 서버를 새로 실행하므로 도구도 새 묶음 ID로 다시 만든다. */
    private void startSession(long batch) {
        guard = new ToolGuard(request, batch, recorder, requests, budgets, masker, LONG, Duration.ofMillis(200));
        targetTools = new TargetTools(guard, access, targets, confirmed, evidenceWriter, masker);
        collector = new RelatedPathCollector(access, targets, requestTargets, observations, confirmed, budgets, locations);
        tool = relatedPathTool(assigner);
    }

    private RelatedPathTool relatedPathTool(ExpansionAssigner assigner) {
        return new RelatedPathTool(guard, access, collector, assigner, locations, programs, observations, confirmed,
                evidence, evidenceWriter, masker);
    }

    // ---- 사전 정의 위치 ----

    @Test
    void 설치_위치와_이름이_같은_경로를_범위_밖에서_찾아_승인한다() throws IOException {
        Files.write(Files.createDirectories(roaming.resolve("Acme Editor\\cache")).resolve("a.bin"), new byte[30]);

        ToolResponse<RelatedPathsResult> response = find();

        assertThat(response.status()).isEqualTo(Status.SUCCESS);
        assertThat(response.data().paths()).extracting(RelatedPath::basis)
                .containsExactlyInAnyOrder(Basis.INSTALL_LOCATION, Basis.PROGRAM_NAME, Basis.PROGRAM_NAME);
        RelatedPath installed = path(response, "Program Files");
        assertThat(installed.sizeBytes()).isEqualTo(100);
        assertThat(installed.outsideInitialScope()).isTrue();
        RelatedPath data = path(response, "Roaming");
        assertThat(data.sizeBytes()).isEqualTo(30);
        assertThat(data.maskedPath()).doesNotContain("gildong");
        assertThat(requestTargets.find(request, data.targetId()).orElseThrow().scopeType())
                .isEqualTo(RequestScope.APPROVED_EXPANSION);
        // 조사 대상 자체도 이름이 같은 경로이며, 초기 수집 결과를 그대로 사용한다.
        RelatedPath self = path(response, "Local");
        assertThat(self.targetId()).isEqualTo(rootId);
        assertThat(self.reused()).isTrue();
        assertThat(self.outsideInitialScope()).isFalse();

        // 승인된 경로의 하위도 다른 도구로 조회할 수 있다.
        ToolResponse<ChildrenResult> children = targetTools.listChildren(data.targetId(), null, null);
        assertThat(children.data().children()).singleElement().satisfies(child -> {
            assertThat(child.name()).isEqualTo("cache");
            assertThat(child.sizeBytes()).isEqualTo(30);
        });
    }

    @Test
    void 근거는_대상과_프로그램을_모두_출처로_남기고_경로를_저장하지_않는다() {
        RelatedPath installed = path(find(), "Program Files");

        TempEvidence saved = evidence.find(request, temporary(installed.evidenceId())).orElseThrow();
        assertThat(saved.type()).isEqualTo(EvidenceType.RELATED_PATH);
        assertThat(saved.sourceTargetId()).isEqualTo(installed.targetId());
        assertThat(saved.sourceProgramId()).isEqualTo(programId);
        assertThat(List.of(saved.sourceMetadataHash(), saved.sourceDirectHash(), saved.sourceCoverageHash()))
                .doesNotContainNull();
        assertThat(saved.content()).doesNotContain("\\", "gildong");
    }

    @Test
    void 이미_조회한_경로는_다시_탐색하지_않고_확장_횟수도_늘리지_않는다() throws IOException {
        RelatedPath first = path(find(), "Program Files");
        long expansions = used(RequestBudget.EXPANSION, BudgetScope.REQUEST);
        Files.write(install.resolve("new.bin"), new byte[500]);

        RelatedPath second = path(find(), "Program Files");

        assertThat(second.reused()).isTrue();
        assertThat(second.targetId()).isEqualTo(first.targetId());
        assertThat(second.sizeBytes()).isEqualTo(100);
        assertThat(second.evidenceId()).isEqualTo(first.evidenceId());
        assertThat(used(RequestBudget.EXPANSION, BudgetScope.REQUEST)).isEqualTo(expansions).isEqualTo(1);
    }

    @Test
    void 확장한_대상에서도_같은_프로그램의_경로를_찾을_수_있다() {
        long installedId = path(find(), "Program Files").targetId();

        assertThat(tool.findRelatedPaths(installedId, programId, null).data().paths())
                .extracting(RelatedPath::targetId).contains(rootId);
    }

    @Test
    void 확정된_대상은_새로_만들지_않고_이전_값과_비교한다() {
        jdbc.update("INSERT INTO target (name, type, absolute_path, registration_status) VALUES ('Acme Editor',"
                + " 'DIRECTORY', ?, 'CONFIRMED')", install.toString());
        long id = jdbc.queryForObject("SELECT max(id) FROM target", Long.class);

        assertThat(path(find(), "Program Files").targetId()).isEqualTo(id);
        assertThat(observations.findTarget(request, id).orElseThrow().changeStatus()).isEqualTo(ChangeStatus.NEW_OBSERVATION);
    }

    // ---- 관련성 ----

    @Test
    void 관련_없는_대상이나_확인하지_않은_프로그램은_거부한다() throws IOException {
        // 초기 범위 안에 있지만 프로그램 이름과 관계없는 폴더
        jdbc.update("UPDATE analysis_request SET root_path = ? WHERE id = ?", local.toString(), request);
        Path other = Files.createDirectories(local.resolve("Unrelated"));
        long otherId = initial(null, other);

        assertFailed(tool.findRelatedPaths(otherId, programId, null), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertFailed(tool.findRelatedPaths(rootId, 999_999L, null), ToolErrorCode.NOT_ALLOWED);
        assertFailed(tool.findRelatedPaths(rootId, data.confirmedProgram(), null), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertThat(expansionTargets()).isZero();
    }

    // ---- 제안 ----

    @Test
    void 이_PC에서_조회한_근거에_이름이_나오는_제안만_조사한다() throws IOException {
        Files.createDirectories(roaming.resolve("AcmeSoft\\Profiles"));
        String id = internal("AcmeSoft 폴더를 확인함");

        ToolResponse<RelatedPathsResult> response = find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeSoft",
                List.of(id)));

        assertThat(response.data().paths()).filteredOn(p -> p.basis() == Basis.PROPOSAL).singleElement()
                .satisfies(p -> assertThat(p.name()).isEqualTo("AcmeSoft"));
        assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "Browser", List.of(id))),
                ToolErrorCode.INSUFFICIENT_EVIDENCE);
    }

    /** 검색 결과 한 문서에 여러 프로그램의 이름이 나오는 것은 흔하므로 연관의 증거가 아니다. */
    @Test
    void 외부_검색에_이름이_함께_나온다는_이유로_다른_프로그램의_경로를_승인하지_않는다() throws IOException {
        Files.createDirectories(roaming.resolve("OtherBrowser\\Profiles"));
        String external = external("Acme Editor와 OtherBrowser는 모두 AppData에 설정을 저장한다.");
        String internal = targetTools.getMetadata(List.of(rootId)).data().targets().getFirst().evidenceId();

        for (List<String> ids : List.of(List.of(external), List.of(external, internal))) {
            assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "OtherBrowser", ids)),
                    ToolErrorCode.INSUFFICIENT_EVIDENCE);
        }

        assertThat(expansionTargets()).isZero();
        assertThat(data.count("temp_evidence", "request_id = ? AND type = 'RELATED_PATH'", request))
                .as("외부 근거를 관련 경로 근거로 바꿔 쓸 수 없다").isZero();
    }

    @Test
    void 외부_근거는_프로그램과_경로를_모두_언급할_때만_함께_인용할_수_있다() throws IOException {
        Files.createDirectories(roaming.resolve("AcmeSoft"));
        String internal = internal("AcmeSoft 폴더를 확인함");

        assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeSoft",
                List.of(internal, external("AcmeSoft는 다른 회사의 제품이다")))), ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertThat(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeSoft",
                List.of(internal, external("Acme Editor는 AcmeSoft에 저장한다")))).data().paths())
                .extracting(RelatedPath::basis).contains(Basis.PROPOSAL);
    }

    @Test
    void 제조사_이름만_확인되는_다른_프로그램의_경로는_승인하지_않는다() throws IOException {
        Files.createDirectories(roaming.resolve("Acme\\Browser"));
        Files.createDirectories(roaming.resolve("Acme\\Editor\\Plugins"));
        String id = internal("Acme 제품");

        assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "Acme\\Browser", List.of(id))),
                ToolErrorCode.INSUFFICIENT_EVIDENCE);
        assertThat(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "Acme\\Editor\\Plugins", List.of(id))).data()
                .paths()).as("이름으로 정해지는 경로의 하위").extracting(RelatedPath::name).contains("Plugins");
    }

    @Test
    void 공용_폴더_전체는_설치_위치나_제안이어도_승인하지_않고_근거가_있는_하위만_승인한다() throws IOException {
        Path common = Files.createDirectories(programFiles.resolve("Common Files"));
        Files.createDirectories(common.resolve("Acme Editor"));
        Files.createDirectories(common.resolve("Other"));
        long shared = install("Acme Editor", common.toString());
        String id = internal("Common Files의 Acme Editor");

        ToolResponse<RelatedPathsResult> response = tool.findRelatedPaths(rootId, shared, List.of(
                new PathProposal(KnownLocation.PROGRAM_FILES, "Common Files\\Acme Editor", List.of(id))));

        assertThat(response.data().unavailable()).singleElement().satisfies(u -> {
            assertThat(u.basis()).isEqualTo(Basis.INSTALL_LOCATION);
            assertThat(u.error().code()).isEqualTo(ToolErrorCode.OUT_OF_SCOPE);
        });
        assertThat(response.data().paths()).extracting(RelatedPath::maskedPath)
                .anyMatch(path -> path.endsWith("Common Files\\Acme Editor"));
        assertThat(targets.findProvisionalByPath(request, common.toString())).isEmpty();
        for (String path : List.of("Common Files", "Common Files\\Other")) {
            assertFailed(tool.findRelatedPaths(rootId, shared,
                    List.of(new PathProposal(KnownLocation.PROGRAM_FILES, path, List.of(id)))),
                    ToolErrorCode.INSUFFICIENT_EVIDENCE);
        }
    }

    @Test
    void 사용할_수_없는_근거로는_제안할_수_없다() {
        String valid = internal("AcmeSoft");
        long invalidated = temporary(external("AcmeSoft 무효"));
        jdbc.update("UPDATE temp_evidence SET validity_status = 'UNVERIFIED' WHERE id = ?", invalidated);
        long foreign = temporary(external("AcmeSoft 다른 요청"));
        long otherRequest = data.request();
        jdbc.update("UPDATE temp_evidence SET request_id = ? WHERE id = ?", otherRequest, foreign);

        for (String id : List.of("T-999999", "C-1", "1", "T-" + invalidated, "T-" + foreign)) {
            assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeSoft", List.of(valid, id))),
                    ToolErrorCode.NOT_ALLOWED);
        }
        assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeSoft", List.of())),
                ToolErrorCode.INVALID_INPUT);
        assertFailed(find(new PathProposal(KnownLocation.ROAMING_APP_DATA, "..\\..\\..", List.of(valid))),
                ToolErrorCode.INVALID_INPUT);
        assertFailed(tool.findRelatedPaths(rootId, programId,
                Collections.nCopies(6, new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeSoft", List.of(valid)))),
                ToolErrorCode.INVALID_INPUT);
        assertThat(expansionTargets()).as("입력이 잘못되면 아무 경로도 조사하지 않는다").isZero();
    }

    @Test
    void 제안한_경로가_없거나_링크이면_이유를_알리고_나머지는_반환한다() throws IOException {
        Path outside = Files.createDirectories(temp.toRealPath().resolve("private"));
        Files.write(outside.resolve("secret.txt"), new byte[7]);
        junction(roaming.resolve("AcmeLink"), outside);
        String id = internal("AcmeLink와 AcmeNone을 사용한다.");

        ToolResponse<RelatedPathsResult> response = find(
                new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeLink", List.of(id)),
                new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeNone", List.of(id)));

        assertThat(response.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(response.data().unavailable()).extracting(u -> u.error().code())
                .containsExactlyInAnyOrder(ToolErrorCode.OUT_OF_SCOPE, ToolErrorCode.NOT_FOUND);
        assertThat(response.data().unavailable()).noneMatch(u -> u.maskedPath().contains("gildong"));
        assertThat(data.count("target", "absolute_path LIKE '%private%' OR absolute_path LIKE '%AcmeLink%'")).isZero();
    }

    @Test
    void 상위_폴더가_링크인_경로도_따라가지_않는다() throws IOException {
        Path outside = Files.createDirectories(temp.toRealPath().resolve("private\\Data"));
        junction(roaming.resolve("AcmeLink"), outside.getParent());
        String id = internal("AcmeLink");

        ToolResponse<RelatedPathsResult> response = find(
                new PathProposal(KnownLocation.ROAMING_APP_DATA, "AcmeLink\\Data", List.of(id)));

        assertThat(response.data().unavailable()).singleElement()
                .satisfies(u -> assertThat(u.error().code()).isEqualTo(ToolErrorCode.OUT_OF_SCOPE));
    }

    // ---- 범위 확장 정책 ----

    @Test
    void 설치_위치가_보호_대상이거나_너무_넓으면_조사하지_않는다() {
        long system = install("Acme Editor", System.getenv("SystemRoot") + "\\System32");
        assertThat(tool.findRelatedPaths(rootId, system, null).data().unavailable()).first()
                .satisfies(u -> assertThat(u.error().code()).isEqualTo(ToolErrorCode.PROTECTED));

        long wide = install("Acme Editor", local.toString());
        assertThat(tool.findRelatedPaths(rootId, wide, null).data().unavailable()).first()
                .satisfies(u -> assertThat(u.error().code()).isEqualTo(ToolErrorCode.OUT_OF_SCOPE));
        assertThat(targets.findProvisionalByPath(request, local.toString())).isEmpty();
    }

    @Test
    void 확장_횟수를_모두_사용하면_새_경로만_거부한다() {
        limit(RequestBudget.EXPANSION, BudgetScope.REQUEST, 0);

        ToolResponse<RelatedPathsResult> response = find();

        assertThat(response.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(response.data().paths()).extracting(RelatedPath::targetId).containsExactly(rootId);
        assertThat(response.data().unavailable()).singleElement()
                .satisfies(u -> assertThat(u.error().code()).isEqualTo(ToolErrorCode.BUDGET_EXCEEDED));
        assertThat(expansionTargets()).isZero();
    }

    @Test
    void 하위_디렉토리가_너무_많으면_일부만_등록하고_용량은_모두_합산한다() throws IOException {
        for (int i = 0; i < RelatedPathCollector.MAX_DIRECTORIES + 5; i++) {
            Files.createDirectory(install.resolve("d" + i));
        }
        Files.write(install.resolve("d7\\x"), new byte[11]);

        ToolResponse<RelatedPathsResult> response = find();

        assertThat(response.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        RelatedPath installed = path(response, "Program Files");
        assertThat(installed.childrenOmitted()).isTrue();
        assertThat(installed.sizeBytes()).isEqualTo(111);
        assertThat(expansionTargets()).isEqualTo(RelatedPathCollector.MAX_DIRECTORIES);
    }

    // ---- 추가 대상의 배정 ----

    @Test
    void 새로_승인한_대상을_현재_묶음에_배정하고_하위는_배정하지_않는다() throws IOException {
        Files.createDirectories(roaming.resolve("Acme Editor\\cache"));

        ToolResponse<RelatedPathsResult> response = find();

        assertThat(path(response, "Program Files").assignment()).isEqualTo(Assignment.CURRENT_BATCH);
        assertThat(assigned()).containsExactlyInAnyOrder(path(response, "Program Files").targetId(),
                path(response, "Roaming").targetId());
        assertThat(path(response, "Local").assignment()).as("초기 대상의 선별은 바꾸지 않는다").isEqualTo(Assignment.NOT_REQUIRED);
        assertThat(path(find(), "Program Files").assignment()).as("다시 찾아도 한 번만 배정").isEqualTo(Assignment.CURRENT_BATCH);
        assertThat(assigned()).hasSize(2);

        nextBatch();
        assertThat(path(find(), "Program Files").assignment()).isEqualTo(Assignment.OTHER_BATCH);
    }

    @Test
    void 제출_한도가_기존_대상의_몫뿐이면_후속_대상으로_남기고_다음_묶음에서_배정한다() {
        jdbc.update("INSERT INTO analysis_batch_target SELECT request_id, id, ? FROM analysis_batch WHERE request_id = ?",
                rootId, request);
        limit(RequestBudget.SUBMIT, BudgetScope.BATCH, 1);

        RelatedPath left = path(find(), "Program Files");

        assertThat(left.assignment()).isEqualTo(Assignment.FOLLOW_UP);
        assertThat(assigned()).containsExactly(rootId);
        assertThat(requestTargets.find(request, left.targetId()).orElseThrow()).satisfies(state -> {
            assertThat(state.analysisStatus()).isEqualTo(TargetAnalysisStatus.NOT_ANALYZED);
            assertThat(state.failureReason()).contains("한도");
        });

        nextBatch();
        RelatedPath next = path(find(), "Program Files");
        assertThat(next.reused()).as("다시 탐색하지 않는다").isTrue();
        assertThat(next.assignment()).isEqualTo(Assignment.CURRENT_BATCH);
        assertThat(requestTargets.find(request, left.targetId()).orElseThrow().analysisStatus())
                .isEqualTo(TargetAnalysisStatus.PENDING);
    }

    @Test
    void 대기_중인_다른_묶음의_제출_한도를_사용하지_않는다() throws IOException {
        long waiting = initial(null, Files.createDirectory(root.resolve("waiting")));
        nextBatch();
        jdbc.update("INSERT INTO analysis_batch_target SELECT request_id, max(id), ? FROM analysis_batch WHERE request_id = ?",
                waiting, request);
        jdbc.update("UPDATE analysis_batch SET status = 'PENDING' WHERE id = (SELECT max(id) FROM analysis_batch)");
        startSession(data.batch(request));
        limit(RequestBudget.SUBMIT, BudgetScope.STAGE, 1);

        assertThat(path(find(), "Program Files").assignment()).isEqualTo(Assignment.FOLLOW_UP);
    }

    @Test
    void 최소_용량보다_작은_대상은_배정하지_않는다() {
        jdbc.update("UPDATE analysis_request SET min_size_bytes = 101 WHERE id = ?", request);

        RelatedPath small = path(find(), "Program Files");

        assertThat(small.assignment()).isEqualTo(Assignment.NOT_REQUIRED);
        assertThat(requestTargets.find(request, small.targetId()).orElseThrow().analysisStatus())
                .isEqualTo(TargetAnalysisStatus.PENDING);
        assertThat(assigned()).isEmpty();
    }

    @Test
    void 묶음마다_추가할_수_있는_대상_수를_제한한다() throws IOException {
        List<PathProposal> proposals = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Files.createDirectory(roaming.resolve("Acme" + i));
            proposals.add(new PathProposal(KnownLocation.ROAMING_APP_DATA, "Acme" + i, List.of(internal("Acme" + i))));
        }

        ToolResponse<RelatedPathsResult> response = find(proposals.toArray(PathProposal[]::new));

        assertThat(assigned()).hasSize(ExpansionAssigner.MAX_PER_BATCH);
        assertThat(response.data().paths()).extracting(RelatedPath::assignment).contains(Assignment.FOLLOW_UP);
    }

    @Test
    void 그룹화_단계에서는_새_경로를_승인하지_않고_이미_수집한_경로만_보여_준다() {
        nextStage("GROUPING", "GROUPING");

        ToolResponse<RelatedPathsResult> response = find();

        assertThat(response.data().paths()).extracting(RelatedPath::targetId).containsExactly(rootId);
        assertThat(response.data().unavailable()).singleElement()
                .satisfies(u -> assertThat(u.error().code()).isEqualTo(ToolErrorCode.STAGE_NOT_ALLOWED));
        assertThat(expansionTargets()).isZero();
        assertThat(used(RequestBudget.EXPANSION, BudgetScope.REQUEST)).isZero();
    }

    @Test
    void 재분석_단계에서_찾은_대상은_후속_대상으로_남긴다() {
        nextStage("REANALYZING", "REANALYSIS");

        assertThat(path(find(), "Program Files").assignment()).isEqualTo(Assignment.FOLLOW_UP);
        assertThat(assigned()).isEmpty();
    }

    // ---- 호출 한도 ----

    @Test
    void 요청_단계_묶음_대상의_사용량을_함께_늘리고_제출_한도는_건드리지_않는다() {
        limit(RequestBudget.SUBMIT, BudgetScope.REQUEST, 3);

        find();

        for (BudgetScope scope : BudgetScope.values()) {
            assertThat(used(RequestBudget.QUERY, scope)).as(scope.name())
                    .isEqualTo(1);
        }
        assertThat(used(RequestBudget.SUBMIT, BudgetScope.REQUEST)).isZero();

        budgets.consume(request, RequestBudget.SUBMIT, 3,
                List.of(new BudgetUsageRepository.Scope(BudgetScope.REQUEST, Long.toString(request))));
        assertThat(find().status()).as("제출 한도를 모두 사용해도 조회할 수 있다").isEqualTo(Status.SUCCESS);
    }

    @Test
    void 대상_한도를_모두_사용하면_그_대상만_거부한다() throws IOException {
        limit(RequestBudget.QUERY, BudgetScope.TARGET, 1);
        long other = initial(rootId, Files.createDirectory(root.resolve("sub")));
        targetTools.getMetadata(List.of(rootId));

        ToolResponse<MetadataResult> response = targetTools.getMetadata(List.of(rootId, other));

        assertThat(response.status()).isEqualTo(Status.PARTIAL_SUCCESS);
        assertThat(response.data().targets()).extracting(TargetInfo::status).containsExactly(Status.FAILED, Status.SUCCESS);
        assertThat(response.data().targets().getFirst().error().code()).isEqualTo(ToolErrorCode.TARGET_BUDGET_EXCEEDED);
        assertFailed(find(), ToolErrorCode.TARGET_BUDGET_EXCEEDED);
    }

    @Test
    void 묶음_한도는_다음_묶음에서_새로_시작하고_단계_한도는_이어진다() {
        limit(RequestBudget.QUERY, BudgetScope.BATCH, 1);
        limit(RequestBudget.QUERY, BudgetScope.STAGE, 2);
        assertThat(targetTools.getMetadata(List.of(rootId)).status()).isEqualTo(Status.SUCCESS);
        assertFailed(targetTools.getMetadata(List.of(rootId)), ToolErrorCode.BUDGET_EXCEEDED);

        nextBatch();
        assertThat(targetTools.getMetadata(List.of(rootId)).status()).isEqualTo(Status.SUCCESS);
        nextBatch();
        assertFailed(targetTools.getMetadata(List.of(rootId)), ToolErrorCode.BUDGET_EXCEEDED);
    }

    @Test
    void 실행_중인_묶음이나_한도가_없으면_거부한다() {
        jdbc.update("DELETE FROM request_budget WHERE request_id = ? AND scope_type = 'STAGE'", request);
        assertFailed(find(), ToolErrorCode.BUDGET_EXCEEDED);

        jdbc.update("UPDATE analysis_batch SET status = 'SUCCEEDED' WHERE request_id = ?", request);
        assertFailed(find(), ToolErrorCode.REQUEST_NOT_READY);
    }

    @Test
    void 잘못된_입력을_반복하면_이번_묶음의_조회를_차단한다() {
        limit(RequestBudget.INVALID_INPUT, BudgetScope.BATCH, 3);
        assertFailed(tool.findRelatedPaths(null, programId, null), ToolErrorCode.INVALID_INPUT);
        assertThat(targetTools.getMetadata(List.of(999_999L)).error().code()).isEqualTo(ToolErrorCode.ALL_FAILED);
        assertThat(targetTools.getMetadata(List.of(rootId)).status()).as("한도 전에는 정상 조회 가능").isEqualTo(Status.SUCCESS);
        assertFailed(tool.findRelatedPaths(999_999L, programId, null), ToolErrorCode.NOT_ALLOWED);

        assertFailed(targetTools.getMetadata(List.of(rootId)), ToolErrorCode.INVALID_INPUT_LIMIT);
        nextBatch();
        assertThat(targetTools.getMetadata(List.of(rootId)).status()).isEqualTo(Status.SUCCESS);
    }

    // ---- 시간 제한과 취소 ----

    @Test
    @Timeout(20)
    void 응답하지_않는_조회도_제한_시간_안에_끝내고_늦은_기록을_막는다() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<Throwable> late = new AtomicReference<>();

        ToolResponse<Object> response = guard.run("test", Duration.ofMillis(100), null, call -> {
            try {
                release.await();
                call.write(() -> jdbc.update("UPDATE request_target SET failure_reason = 'late' WHERE request_id = ?", request));
            } catch (InterruptedException | RuntimeException e) {
                late.set(e);
            } finally {
                finished.countDown();
            }
            return null;
        });

        assertFailed(response, ToolErrorCode.TIME_LIMIT_EXCEEDED);
        assertThat(response.error().retryable()).isTrue();
        release.countDown();
        finished.await();
        assertThat(late.get()).isInstanceOf(ToolException.class);
        assertThat(data.count("request_target", "request_id = ? AND failure_reason = 'late'", request)).isZero();
    }

    @Test
    void 시간_제한으로_멈춘_경로는_불완전하게_기록하고_다음에_이어서_조회한다() throws IOException {
        for (int i = 0; i < 20; i++) {
            Files.write(Files.createDirectory(install.resolve("d" + i)).resolve("x"), new byte[10]);
        }
        AnalysisRequest current = requests.findById(request).orElseThrow();
        // 실제 시간에 의존하지 않도록 항목을 몇 개 확인한 뒤 제한 시간이 된 것으로 만든다.
        AtomicInteger checks = new AtomicInteger();
        ToolCall stopped = new ToolCall(current, budgets.requireRunningBatch(request), Set.of(), new ToolCall.Limit(LONG),
                requests, budgets, recorder) {
            @Override
            boolean shouldStop() {
                return checks.incrementAndGet() > 10;
            }
        };
        RelatedPathCollector.Collected partial = collector.collect(stopped, install, collected -> {
            assigner.assign(stopped, collected.allowed());
            return collected;
        });
        assertThat(partial.allowed().observation().isSizeComplete()).isFalse();
        assertThat(requestTargets.find(request, partial.allowed().target().id()).orElseThrow()).satisfies(state -> {
            assertThat(state.analysisStatus()).isEqualTo(TargetAnalysisStatus.NOT_ANALYZED);
            assertThat(state.failureReason()).isEqualTo(RelatedPathCollector.SCAN_STOPPED);
        });

        RelatedPath completed = path(find(), "Program Files");
        assertThat(completed.reused()).isFalse();
        assertThat(completed.sizeIncomplete()).isFalse();
        assertThat(completed.sizeBytes()).isEqualTo(300);
        assertThat(completed.targetId()).isEqualTo(partial.allowed().target().id());
    }

    @Test
    void 다시_조회할_때_사라진_하위_대상은_삭제로_기록한다() throws IOException {
        Path removed = Files.createDirectory(install.resolve("old"));
        RelatedPath first = path(find(), "Program Files");
        long child = targetTools.listChildren(first.targetId(), null, null).data().children().getFirst().targetId();
        jdbc.update("UPDATE request_target SET failure_reason = ? WHERE request_id = ? AND target_id = ?",
                RelatedPathCollector.SCAN_STOPPED, request,
                first.targetId());
        Files.delete(removed);

        assertThat(path(find(), "Program Files").reused()).isFalse();

        assertThat(observations.findTarget(request, child).orElseThrow().changeStatus())
                .isEqualTo(ChangeStatus.DELETED_CONFIRMED);
    }

    @Test
    @Timeout(20)
    void 실행_중에_취소하면_멈추고_아무것도_기록하지_않는다() {
        ToolResponse<Object> response = guard.run("test", LONG, null, call -> {
            jdbc.update("UPDATE analysis_request SET cancel_requested_at = ? WHERE id = ?", NOW.toString(), request);
            while (!call.shouldStop()) {
                Thread.onSpinWait();
            }
            collector.collect(call, install, collected -> collected);
            return null;
        });

        assertFailed(response, ToolErrorCode.REQUEST_CLOSED);
        assertThat(expansionTargets()).isZero();
        assertFailed(find(), ToolErrorCode.REQUEST_CLOSED);
    }

    // ---- 이전 묶음의 호출 ----

    /** 잠금을 얻기 전에 묶음이 바뀐 호출은 요청이 열려 있어도 아무것도 바꿀 수 없다. */
    @Test
    void 실행_중에_다음_묶음이_시작되면_경로를_승인하거나_배정하지_않는다() {
        ToolResponse<Object> response = guard.run("test", LONG, null, call -> {
            jdbc.update("UPDATE analysis_batch SET status = 'SUCCEEDED' WHERE request_id = ?", request);
            data.batch(request);
            return collector.collect(call, install, collected -> {
                assigner.assign(call, collected.allowed());
                return null;
            });
        });

        assertFailed(response, ToolErrorCode.BATCH_CLOSED);
        assertThat(expansionTargets()).isZero();
        assertThat(assigned()).isEmpty();
        assertThat(used(RequestBudget.EXPANSION, BudgetScope.REQUEST)).isZero();
    }

    @Test
    void 실행_중에_묶음이_끝나거나_단계가_바뀌면_기록하지_않는다() {
        for (String change : List.of("UPDATE analysis_request SET status = 'GROUPING' WHERE id = ?",
                "UPDATE analysis_batch SET status = 'FAILED' WHERE request_id = ?")) {
            ToolResponse<Object> response = guard.run("test", LONG, null, call -> {
                jdbc.update(change, request);
                call.write(() -> jdbc.update("UPDATE request_target SET failure_reason = 'late' WHERE request_id = ?", request));
                return null;
            });
            assertThat(response.error().code()).as(change).isIn(ToolErrorCode.BATCH_CLOSED, ToolErrorCode.REQUEST_NOT_READY);
        }
        assertThat(data.count("request_target", "request_id = ? AND failure_reason = 'late'", request)).isZero();
    }

    @Test
    @Timeout(20)
    void 묶음이_끝나면_오래_걸리는_탐색도_멈춘다() {
        ToolResponse<Object> response = guard.run("test", LONG, null, call -> {
            jdbc.update("UPDATE analysis_batch SET status = 'SUCCEEDED' WHERE request_id = ?", request);
            data.batch(request);
            while (!call.shouldStop()) {
                Thread.onSpinWait();
            }
            call.check();
            return null;
        });

        assertFailed(response, ToolErrorCode.BATCH_CLOSED);
    }

    /** 이전 세션의 서버가 남아 새 호출을 보내도 다음 묶음의 한도와 데이터를 사용할 수 없다. */
    @Test
    void 이전_세션의_새_호출과_잘못된_입력은_다음_묶음에_영향을_주지_않는다() {
        RelatedPathTool oldTool = tool;
        TargetTools oldTargets = targetTools;
        ToolGuard oldGuard = guard;
        nextBatch();

        assertFailed(oldTool.findRelatedPaths(rootId, programId, null), ToolErrorCode.BATCH_CLOSED);
        assertFailed(oldTargets.getMetadata(List.of(rootId)), ToolErrorCode.BATCH_CLOSED);
        oldGuard.recordInvalidInput(RequestBudget.INVALID_INPUT);

        assertThat(expansionTargets()).isZero();
        assertThat(used(RequestBudget.QUERY, BudgetScope.REQUEST)).isZero();
        assertThat(used(RequestBudget.INVALID_INPUT, BudgetScope.BATCH)).isZero();
        assertThat(targetTools.getMetadata(List.of(rootId)).status()).isEqualTo(Status.SUCCESS);
    }

    // ---- 수집과 배정의 일관성 ----

    /** 수집만 기록된 채 멈추면 분석하지 않은 대상이 정상 제외된 것처럼 보이므로 함께 취소되어야 한다. */
    @Test
    void 배정하지_못하고_중단되면_수집한_대상도_남기지_않고_다음에_다시_배정한다() {
        ExpansionAssigner failing = new ExpansionAssigner(null, budgets, requestTargets, confirmed) {
            @Override
            Assignment assign(ToolCall call, TargetAccess.Allowed allowed) {
                throw new IllegalStateException("중단");
            }
        };

        assertFailed(relatedPathTool(failing).findRelatedPaths(rootId, programId, null), ToolErrorCode.INTERNAL_ERROR);

        assertThat(expansionTargets()).isZero();
        assertThat(assigned()).isEmpty();
        assertThat(data.count("temp_evidence", "request_id = ?", request)).isZero();
        assertThat(path(find(), "Program Files").assignment()).isEqualTo(Assignment.CURRENT_BATCH);
    }

    // ---- 준비 ----

    private void nextStage(String requestStatus, String batchStage) {
        startSession(data.nextStage(request, requestStatus, batchStage));
    }

    /** 이 대상을 조회한 근거 */
    private String internal(String content) {
        String id = external(content);
        jdbc.update("UPDATE temp_evidence SET type = 'METADATA', source_target_id = ? WHERE id = ?", rootId, temporary(id));
        return id;
    }

    private ToolResponse<RelatedPathsResult> find(PathProposal... proposals) {
        return tool.findRelatedPaths(rootId, programId, List.of(proposals));
    }

    /** 이전에 등록한 프로그램을 지우고 하나만 설치된 상태로 만든다. */
    private long install(String name, String location) {
        registry.clear();
        registry.install(ProgramSource.HKLM_64, "key" + System.nanoTime(), name, "3.2", location);
        List<Long> before = programIds();
        recorder.writeWhileOpen(request, () -> programRecorder.record(request, new InstalledProgramScanner(registry).scan()));
        List<Long> after = new ArrayList<>(programIds());
        after.removeAll(before);
        return after.getFirst();
    }

    private List<Long> programIds() {
        return jdbc.queryForList("SELECT id FROM program", Long.class);
    }

    private long initial(Long parentId, Path path) {
        long id = targets.insertProvisional(request, parentId, path.getFileName().toString(), TargetType.DIRECTORY,
                path.toString());
        requestTargets.add(request, id, RequestScope.INITIAL);
        observations.saveTarget(new TargetObservation(request, id, NOW, ProtectionStatus.GENERAL, NOW,
                CoverageStatus.COMPLETE, 0, "c", "m", 5L, "d", ScanStatus.SUCCESS, ChangeStatus.NEW_OBSERVATION, 0, false, null));
        return id;
    }

    private String external(String content) {
        jdbc.update("INSERT INTO temp_evidence (request_id, type, source, content, content_hash, collected_at)"
                + " VALUES (?, 'EXTERNAL_SEARCH', 'test', ?, ?, ?)", request, content, "h" + content.hashCode(), NOW.toString());
        return "T-" + jdbc.queryForObject("SELECT max(id) FROM temp_evidence", Long.class);
    }

    private static long temporary(String evidenceId) {
        return Long.parseLong(evidenceId.substring(2));
    }

    private void junction(Path link, Path target) throws IOException {
        try {
            assertThat(new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()).isZero();
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private void nextBatch() {
        jdbc.update("UPDATE analysis_batch SET status = 'SUCCEEDED' WHERE request_id = ?", request);
        startSession(data.batch(request));
    }

    private void limit(String type, BudgetScope scope, long limit) {
        jdbc.update("UPDATE request_budget SET limit_value = ? WHERE request_id = ? AND budget_type = ? AND scope_type = ?",
                limit, request, type, scope.name());
    }

    private long used(String type, BudgetScope scope) {
        return jdbc.queryForObject("SELECT sum(used_value) FROM request_budget WHERE request_id = ? AND budget_type = ?"
                + " AND scope_type = ?", Long.class, request, type, scope.name());
    }

    private List<Long> assigned() {
        return jdbc.queryForList("SELECT target_id FROM analysis_batch_target WHERE request_id = ?", Long.class, request);
    }

    private long expansionTargets() {
        return data.count("request_target", "request_id = ? AND scope_type = 'APPROVED_EXPANSION'", request);
    }

    private static RelatedPath path(ToolResponse<RelatedPathsResult> response, String parent) {
        assertThat(response.data()).as(String.valueOf(response.error())).isNotNull();
        return response.data().paths().stream().filter(p -> p.maskedPath().contains("\\" + parent + "\\Acme Editor"))
                .findFirst().orElseThrow(() -> new AssertionError(response.toString()));
    }

    private static void assertFailed(ToolResponse<?> response, ToolErrorCode code) {
        assertThat(response.status()).isEqualTo(Status.FAILED);
        assertThat(response.error().code()).isEqualTo(code);
        assertThat(response.data()).isNull();
    }
}
