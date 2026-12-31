package com.aiagent.core.program;

import static com.aiagent.core.model.ProgramChangeStatus.*;
import static com.aiagent.core.model.ProgramSource.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.aiagent.core.model.InstallationStatus;
import com.aiagent.core.model.Program;
import com.aiagent.core.model.ProgramChangeStatus;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProgramSourceResult;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.ProgramRepository;
import com.aiagent.core.testing.FakeUninstallRegistry;
import com.aiagent.core.testing.TestData;
import com.aiagent.core.testing.TestDatabase;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class InstalledProgramRecorderTest {

    @TempDir
    Path tempDir;

    private final FakeUninstallRegistry registry = new FakeUninstallRegistry();
    private JdbcTemplate jdbc;
    private ProgramRepository programs;
    private ObservationRepository observations;
    private InstalledProgramRecorder recorder;
    private long request;

    @BeforeEach
    void createDatabase() {
        DataSource dataSource = TestDatabase.create(tempDir.resolve("test.db"));
        jdbc = new JdbcTemplate(dataSource);
        programs = new ProgramRepository(jdbc);
        observations = new ObservationRepository(jdbc, programs);
        recorder = new InstalledProgramRecorder(programs, observations);
        request = new TestData(jdbc).request();
    }

    @Test
    void 처음_발견한_프로그램은_임시로_등록한다() {
        registry.install(HKLM_64, "app", "App", "1", "C:\\App");

        long id = only(record(), NEW_OBSERVATION);

        assertThat(programs.findVisible(request, id)).map(Program::name).contains("App");
        ProgramObservation saved = observation(id);
        assertThat(saved.version()).isEqualTo("1");
        assertThat(saved.installLocation()).isEqualTo("C:\\App");
        assertThat(saved.installationStatus()).isEqualTo(InstallationStatus.INSTALLED);
        assertThat(saved.registrations()).isEqualTo("HKLM_64\\APP");
    }

    @Test
    void 이전_확정_정보와_비교해_변경과_미변경을_구분한다() {
        long same = confirmed("1", "C:\\Same", "INSTALLED", "HKLM_64\\SAME");
        long updated = confirmed("1", "C:\\Updated", "INSTALLED", "HKLM_64\\UPDATED");
        long moved = confirmed("1", "C:\\Old", "INSTALLED", "HKCU\\MOVED");
        long returned = confirmed("1", null, "UNKNOWN", "HKCU\\RETURNED");
        registry.install(HKLM_64, "Same", "Same", "1", "C:\\Same\\");
        registry.install(HKLM_64, "Updated", "Updated", "2", "C:\\Updated");
        registry.install(HKCU, "Moved", "Moved", "1", "C:\\New");
        registry.install(HKCU, "Returned", "Returned", "1", null);

        assertThat(record()).isEqualTo(Map.of(UNCHANGED, List.of(same), CHANGED, List.of(updated, moved, returned)));
    }

    @Test
    void 목록에_없으면_제거_가능성만_기록하고_제거를_확정하지_않는다() {
        long gone = confirmed("1", "C:\\App", "INSTALLED", "HKLM_64\\APP");

        assertThat(only(record(), REMOVAL_SUSPECTED)).isEqualTo(gone);

        assertThat(observation(gone).installationStatus()).isEqualTo(InstallationStatus.UNKNOWN);
        assertThat(observation(gone).collectedAt()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT installation_status FROM program_metadata", String.class)).isEqualTo("INSTALLED");
    }

    @Test
    void 조회하지_못한_출처의_프로그램은_제거_가능성이_아니라_미확인이다() {
        long failedSource = confirmed("1", null, "INSTALLED", "HKLM_64\\A");
        long failedEntry = confirmed("1", null, "INSTALLED", "HKLM_32\\B");
        long partlyFailed = confirmed("1", null, "INSTALLED", "HKCU\\C\\HKLM_64\\C");
        long unknownPlace = confirmed("1", null, "INSTALLED", null);
        long gone = confirmed("1", null, "INSTALLED", "HKLM_32\\D");
        registry.fail(HKLM_64, "WIN32_5");
        registry.put(HKLM_32, "B", null);

        assertThat(record()).isEqualTo(Map.of(UNKNOWN, List.of(failedSource, failedEntry, partlyFailed, unknownPlace),
                REMOVAL_SUSPECTED, List.of(gone)));

        assertThat(observation(failedSource).collectedAt()).isNull();
        assertThat(observations.findProgramSources(request)).filteredOn(s -> s.scanStatus() != ScanStatus.SUCCESS)
                .extracting(ProgramSourceResult::source, ProgramSourceResult::scanStatus, ProgramSourceResult::failureCode)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(HKLM_32, ScanStatus.PARTIAL_SUCCESS, "WIN32_5"),
                        org.assertj.core.groups.Tuple.tuple(HKLM_64, ScanStatus.FAILED, "WIN32_5"));
    }

    @Test
    void 여러_출처의_같은_항목은_한_프로그램으로_합치고_이름만_같으면_합치지_않는다() {
        registry.install(HKLM_64, "{A}", "App", "1", "C:\\App");
        registry.install(HKLM_32, "{a}", "App", "1", "C:\\App");
        registry.install(HKLM_32, "other", "App", "1", "C:\\App");

        List<Long> ids = record().get(NEW_OBSERVATION);

        assertThat(ids).hasSize(2);
        assertThat(observation(ids.getFirst()).registrations()).isEqualTo("HKLM_64\\{A}\\HKLM_32\\{A}");
        assertThat(observation(ids.getLast()).registrations()).isEqualTo("HKLM_32\\OTHER");
    }

    @Test
    void 중복_등록_중_하나만_사라지거나_조회하지_못하면_설치된_상태이다() {
        long removedOne = confirmed("1", null, "INSTALLED", "HKLM_64\\A\\HKCU\\A");
        long failedOne = confirmed("1", null, "INSTALLED", "HKLM_32\\B\\HKCU\\B");
        registry.install(HKCU, "A", "A", "1", null);
        registry.install(HKCU, "B", "B", "1", null);
        registry.fail(HKLM_32, "WIN32_5");

        assertThat(record()).isEqualTo(Map.of(UNCHANGED, List.of(removedOne, failedOne)));

        assertThat(observation(removedOne).registrations()).isEqualTo("HKCU\\A");
        assertThat(observation(failedOne).registrations()).as("조회하지 못한 위치 유지").isEqualTo("HKCU\\B\\HKLM_32\\B");
    }

    @Test
    void 중복이던_항목의_값이_갈라지면_새_프로그램으로_구분한다() {
        long program = confirmed("1", null, "INSTALLED", "HKLM_64\\A\\HKLM_32\\A");
        registry.install(HKLM_64, "A", "A", "1", null);
        registry.install(HKLM_32, "A", "A", "2", null);

        Map<ProgramChangeStatus, List<Long>> changes = record();

        assertThat(changes.get(UNCHANGED)).containsExactly(program);
        assertThat(observation(program).registrations()).isEqualTo("HKLM_64\\A");
        assertThat(observation(only(changes, NEW_OBSERVATION)).version()).isEqualTo("2");
    }

    @Test
    void 같은_요청에서_다시_조회하면_ID를_유지하고_관찰값만_바꾼다() {
        registry.install(HKLM_64, "app", "App", "1", null);
        long id = only(record(), NEW_OBSERVATION);
        registry.install(HKLM_64, "app", "App", "2", null);
        registry.fail(HKCU, "WIN32_5");

        assertThat(only(record(), NEW_OBSERVATION)).isEqualTo(id);

        assertThat(observation(id).version()).isEqualTo("2");
        assertThat(observations.findProgramSources(request)).hasSize(4);
        registry.remove(HKLM_64, "app");
        assertThat(only(record(), UNKNOWN)).as("확정된 적이 없어 제거라고 볼 수 없음").isEqualTo(id);
    }

    @Test
    void 다른_요청이_등록한_임시_프로그램은_사용하지_않는다() {
        registry.install(HKLM_64, "app", "App", "1", null);
        long first = only(record(), NEW_OBSERVATION);
        request = new TestData(jdbc).request();

        assertThat(only(record(), NEW_OBSERVATION)).isNotEqualTo(first);
    }

    private Map<ProgramChangeStatus, List<Long>> record() {
        return recorder.record(request, new InstalledProgramScanner(registry).scan());
    }

    private static long only(Map<ProgramChangeStatus, List<Long>> changes, ProgramChangeStatus status) {
        assertThat(changes).containsKey(status);
        assertThat(changes.get(status)).hasSize(1);
        return changes.get(status).getFirst();
    }

    private ProgramObservation observation(long program) {
        return observations.findProgram(request, program).orElseThrow();
    }

    private long confirmed(String version, String location, String status, String registrations) {
        long id = new TestData(jdbc).confirmedProgram();
        jdbc.update("INSERT INTO program_metadata VALUES (?, ?, ?, ?, '2026-12-01T00:00:00Z', ?)", id, version, location,
                status, registrations);
        return id;
    }
}
