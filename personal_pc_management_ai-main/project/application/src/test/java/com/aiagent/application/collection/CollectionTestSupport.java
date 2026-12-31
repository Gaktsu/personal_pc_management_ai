package com.aiagent.application.collection;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import com.aiagent.application.finalization.FinalizationInput;
import com.aiagent.application.finalization.FinalizationService;
import com.aiagent.application.finalization.RequestResultView;
import com.aiagent.application.repository.AnalysisBatchRepository;
import com.aiagent.application.repository.RequestControlRepository;
import com.aiagent.application.repository.ScanRecordRepository;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.program.InstalledProgramRecorder;
import com.aiagent.core.program.InstalledProgramScanner;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.RequestRepository;
import com.aiagent.core.scan.ScanPolicy;
import com.aiagent.core.testing.TestData;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** 임시 폴더의 실제 파일을 탐색하고 임시 DB에 저장하는 테스트의 공통 기능 */
@SpringBootTest
@DirtiesContext // 임시 DB는 테스트 클래스마다 삭제되므로 다음 클래스가 이 컨텍스트를 재사용하지 않게 한다.
abstract class CollectionTestSupport {

    static final List<String> CONFIRMED_TABLES = List.of("program", "program_metadata", "target_metadata",
            "analysis_result", "evidence", "analysis_evidence", "program_target", "program_target_evidence");

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("pc-agent.database.path", () -> tempDir.resolve("collection.db"));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired CollectionService collection;
    @Autowired SelectionService selection;
    @Autowired FinalizationService finalization;
    @Autowired RequestControlRepository control;
    @Autowired RequestRepository requests;
    @Autowired ObservationRepository observations;
    @Autowired AnalysisBatchRepository batches;
    @Autowired ScanRecorder recorder;
    @Autowired MissingTargetFinder missingTargets;
    @Autowired ScanRecordRepository records;
    @Autowired InstalledProgramScanner programScanner;
    @Autowired InstalledProgramRecorder programRecorder;

    TestData data;
    Path root;
    long request;

    @BeforeEach
    void createRoot() throws IOException {
        data = new TestData(jdbc);
        root = Files.createDirectory(tempDir.toRealPath().resolve(UUID.randomUUID().toString()));
    }

    CollectionResult collect(long minSizeBytes) {
        return collect(root, minSizeBytes);
    }

    CollectionResult collect(Path start, long minSizeBytes) {
        request = collection.createRequest(start, minSizeBytes, "{}");
        return collection.collect(request);
    }

    /** 파일 시스템 변화를 끼워 넣는 정책으로 탐색한다. */
    CollectionResult collectWith(Function<Path, ScanPolicy> policies) {
        return collectWith(root, 0, policies);
    }

    CollectionResult collectWith(Path start, long minSizeBytes, Function<Path, ScanPolicy> policies) {
        request = collection.createRequest(start, minSizeBytes, "{}");
        return new CollectionService(transaction, control, requests, recorder, missingTargets, records,
                programScanner, programRecorder, policies)
                .collect(request);
    }

    SelectionResult select() {
        return selection.select(request, 10);
    }

    RequestResultView complete() {
        return finalization.complete(request, FinalizationInput.NONE);
    }

    /** 현재 상태를 확정 메타데이터로 만든다. */
    void confirmCurrentState() {
        collect(0);
        select();
        complete();
    }

    long target(String path) {
        return jdbc.queryForObject("SELECT id FROM target WHERE absolute_path = ?", Long.class, absolute(path));
    }

    boolean isRegistered(String path) {
        return data.count("target", "absolute_path = ?", absolute(path)) > 0;
    }

    String absolute(String path) {
        return path.isEmpty() ? root.toString() : root.resolve(path).toString();
    }

    TargetObservation observation(String path) {
        return observations.findTarget(request, target(path)).orElseThrow();
    }

    /** 확정 메타데이터와 같은 지문으로 검토한 기존 판단. 근거를 주지 않으면 대상 자신을 출처로 하는 근거를 사용한다. */
    void judge(String path, long... evidence) {
        long target = target(path);
        long result = jdbc.queryForObject("INSERT INTO analysis_result (target_id, purpose, decision_status, confirmed_facts,"
                + " inference, analysis_scope, analyzed_at, analyzed_metadata_hash, analyzed_direct_hash,"
                + " analyzed_coverage_hash, validity_status, last_validated_metadata_hash, last_validated_direct_hash,"
                + " last_validated_coverage_hash, last_validated_at)"
                + " SELECT target_id, 'old', 'NOT_CANDIDATE', 'f', 'i', 's', '2026-01-01T00:00:00Z', metadata_hash,"
                + " direct_metadata_hash, coverage_hash, 'VALID', metadata_hash, direct_metadata_hash, coverage_hash,"
                + " '2026-01-01T00:00:00Z' FROM target_metadata WHERE target_id = ? RETURNING id", Long.class, target);
        long[] used = evidence.length > 0 ? evidence : new long[] {data.confirmedEvidence(target)};
        for (long id : used) {
            jdbc.update("INSERT INTO analysis_evidence VALUES (?, ?)", result, id);
        }
    }

    String validity(String path) {
        return jdbc.queryForObject("SELECT validity_status FROM analysis_result WHERE target_id = ?", String.class,
                target(path));
    }

    String analysisStatus(String path) {
        return jdbc.queryForObject("SELECT analysis_status FROM request_target WHERE request_id = ? AND target_id = ?",
                String.class, request, target(path));
    }

    Map<String, List<Map<String, Object>>> confirmedData() {
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        CONFIRMED_TABLES.forEach(table -> rows.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY rowid")));
        rows.put("target", jdbc.queryForList("SELECT * FROM target WHERE registration_status <> 'PROVISIONAL' ORDER BY id"));
        return rows;
    }

    Path write(String path, int size) {
        try {
            Path file = root.resolve(path);
            Files.createDirectories(file.getParent());
            return Files.write(file, new byte[size]);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 같은 경로를 다시 사용하는 테스트끼리 확정 데이터를 공유하지 않도록 비운다. */
    void clearConfirmedData() {
        for (String table : List.of("program_target_evidence", "program_target", "analysis_evidence", "analysis_result",
                "evidence", "target_metadata", "target")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    interface DriveAction {
        void run(Path drive) throws Exception;
    }

    /**
     * 사용하지 않는 드라이브 문자로 작업하고, 끝나면 연결을 해제한다.
     * 드라이브 문자는 모든 프로세스가 공유하므로, 동시에 실행되는 다른 테스트 프로세스와 겹치지 않도록 파일 잠금을 얻는다.
     */
    void onDrive(DriveAction action) throws Exception {
        Path lockFile = Path.of(System.getProperty("java.io.tmpdir"), "pc-cleanup-test-drive.lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            Path drive = freeDrive();
            try {
                action.run(drive);
            } finally {
                attach(drive, "");
            }
        }
    }

    /** 드라이브 문자에 연결된 폴더를 바꾼다. 빈 문자열이면 분리만 한다. */
    void attach(Path drive, String folder) {
        String letter = drive.toString().substring(0, 2);
        try {
            if (Files.exists(drive)) {
                run("subst", letter, "/D");
            }
            if (!folder.isEmpty()) {
                run("subst", letter, root.resolve(folder).toString());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 취소 확인 간격(200ms)보다 오래 기다린다. */
    static void pause() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static void deleteTree(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    static Path freeDrive() {
        // 함께 실행되는 core 테스트가 Y부터 사용하므로 겹치지 않는 문자부터 찾는다.
        for (char letter = 'R'; letter > 'D'; letter--) {
            Path drive = Path.of(letter + ":\\");
            if (Files.notExists(drive)) {
                return drive;
            }
        }
        throw new IllegalStateException("사용할 수 있는 드라이브 문자가 없음");
    }

    static void run(String... command) throws IOException, InterruptedException {
        List<String> line = new ArrayList<>(List.of("cmd", "/c"));
        line.addAll(List.of(command));
        Process process = new ProcessBuilder(line)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor()).isZero();
    }

    /** 디렉토리의 목록 조회 권한을 막고 실행한 뒤 원래 권한으로 되돌린다. */
    static void withListingDenied(Path directory, Runnable action) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class);
        List<AclEntry> original = view.getAcl();
        List<AclEntry> denied = new ArrayList<>(original);
        denied.add(0, AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(view.getOwner())
                .setPermissions(AclEntryPermission.LIST_DIRECTORY).build());
        view.setAcl(denied);
        try {
            action.run();
        } finally {
            view.setAcl(original);
        }
    }
}
