package com.aiagent.core.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@EnabledOnOs(OS.WINDOWS)
class SafetyScanPolicyTest {

    private final SystemProtectionRules rules = new SystemProtectionRules(Path.of("C:\\Windows"));

    @TempDir
    Path tempDir;

    Path allowed;
    Path outside;
    final List<ScannedEntry> entries = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        Path base = tempDir.toRealPath();
        allowed = Files.createDirectory(base.resolve("allowed"));
        outside = Files.createDirectory(base.resolve("outside"));
        Files.write(allowed.resolve("a.txt"), new byte[5]);
        Files.write(outside.resolve("secret.txt"), new byte[100]);
    }

    @ParameterizedTest
    @ValueSource(strings = {"C:\\Windows", "c:\\WINDOWS\\system32\\drivers", "C:\\pagefile.sys",
            "D:\\System Volume Information", "C:\\Recovery\\x", "C:\\Program Files\\windows defender\\a.exe",
            "C:\\ProgramData\\Microsoft\\Windows\\WER", "C:\\Users\\me\\NTUSER.DAT",
            "C:\\Users\\me\\AppData\\Local\\Microsoft\\Windows\\UsrClass.dat"})
    void 시스템_경로를_대소문자와_관계없이_보호_대상으로_판별한다(String path) {
        assertThat(rules.classify(Path.of(path))).isEqualTo(ProtectionStatus.PROTECTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"C:\\Program Files\\App", "C:\\Program Files (x86)\\App", "C:\\ProgramData\\App",
            "C:\\Users\\me\\AppData", "C:\\Users\\me\\AppData\\Local\\App\\Cache", "C:\\Users\\me\\Downloads",
            "C:\\WindowsData", "C:\\data\\Windows"})
    void 일반_프로그램과_사용자_데이터는_보호하지_않는다(String path) {
        assertThat(rules.classify(Path.of(path))).isEqualTo(ProtectionStatus.GENERAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"C:\\", "C:\\Program Files", "C:\\ProgramData", "C:\\Users", "C:\\Users\\me",
            "C:\\$Recycle.Bin\\x", "C:\\Windows.old", "C:\\Users\\me\\AppData\\Local\\Microsoft\\Windows\\INetCache",
            "\\\\localhost\\C$\\Windows"})
    void 보호_경로를_포함하거나_확실하지_않은_경로는_미확인이다(String path) {
        assertThat(rules.classify(Path.of(path))).isEqualTo(ProtectionStatus.UNKNOWN);
    }

    @Test
    void SUBST_드라이브로_시스템_경로를_일반_대상으로_바꿀_수_없다() throws Exception {
        Path drive = freeDrive();
        String letter = drive.toString().substring(0, 2);
        run("subst", letter, "C:\\Windows\\System32");
        try {
            assertThat(new SystemProtectionRules(Path.of("C:\\Windows")).classify(drive.resolve("drivers")))
                    .isEqualTo(ProtectionStatus.UNKNOWN);
        } finally {
            run("subst", letter, "/D");
        }
    }

    @Test
    void 허용_범위_안에서는_정상_탐색한다() {
        ScannedEntry result = scan(Path.of(allowed.toString().toUpperCase()), policy(allowed));

        assertThat(result.path().toString()).isEqualTo(allowed.toString());
        assertThat(result.sizeBytes()).isEqualTo(5);
        assertThat(result.fingerprint()).isNotNull();
    }

    @Test
    void 허용_범위_밖의_시작_경로는_조회하지_않는다() {
        assertBlocked(scan(outside, policy(allowed)));
        assertBlocked(scan(allowed.resolve("..\\outside"), policy(allowed)));
        assertBlocked(scan(allowed.resolveSibling("allowed2"), policy(allowed)));
        assertBlocked(scan(allowed.getParent(), policy(allowed)));
    }

    @Test
    void 범위_안의_접합점을_시작_경로로_지정해도_범위를_벗어날_수_없다() throws Exception {
        Path link = allowed.resolve("link");
        run("mklink", "/J", link.toString(), outside.toString());

        assertBlocked(scan(link, policy(allowed)));
        entries.clear();
        ScannedEntry result = scan(allowed, policy(allowed));

        assertThat(result.sizeBytes()).isEqualTo(5);
        assertThat(entries).noneMatch(e -> e.path().endsWith("secret.txt"));
    }

    @Test
    void 허용한_접합점이_나중에_다른_곳을_가리키면_차단한다() throws Exception {
        Path link = allowed.resolveSibling("link");
        run("mklink", "/J", link.toString(), allowed.toString());
        ScanPolicy policy = policy(link);
        assertThat(scan(link, policy).sizeBytes()).isEqualTo(5);

        Files.delete(link);
        run("mklink", "/J", link.toString(), outside.toString());

        assertBlocked(scan(link, policy));
    }

    @Test
    void 접합점으로_보호_대상을_일반_대상으로_바꿀_수_없다() throws Exception {
        // 실제 시스템 폴더 대신 임시 폴더를 Windows 설치 경로로 간주한다.
        Path windows = Files.createDirectory(allowed.resolve("os"));
        Path link = allowed.resolve("link");
        run("mklink", "/J", link.toString(), windows.toString());

        ScannedEntry result = scan(link, new SafetyScanPolicy(List.of(allowed), new SystemProtectionRules(windows)));

        assertThat(result.path()).isEqualTo(windows);
        assertThat(result.protectionStatus()).isEqualTo(ProtectionStatus.PROTECTED);
    }

    @Test
    void 허용_경로가_없으면_모두_차단한다() {
        assertBlocked(scan(allowed, new SafetyScanPolicy(List.of())));
    }

    private static ScanPolicy policy(Path root) {
        return new SafetyScanPolicy(List.of(root));
    }

    private ScannedEntry scan(Path start, ScanPolicy policy) {
        return new FileScanner().scan(start, policy, () -> false, entries::add).root();
    }

    private static void assertBlocked(ScannedEntry entry) {
        assertThat(entry.issue()).isEqualTo(ScanIssue.OUT_OF_SCOPE);
        assertThat(entry.scanStatus()).isEqualTo(ScanStatus.NOT_SCANNED);
        assertThat(entry.coverageStatus()).isEqualTo(CoverageStatus.UNOBSERVED);
        assertThat(entry.sizeBytes()).isNull();
        assertThat(entry.fingerprint()).isNull();
    }

    private static Path freeDrive() {
        for (char letter = 'Z'; letter > 'D'; letter--) {
            Path drive = Path.of(letter + ":\\");
            if (Files.notExists(drive)) {
                return drive;
            }
        }
        throw new IllegalStateException("사용할 수 있는 드라이브 문자가 없음");
    }

    private static void run(String... command) throws IOException, InterruptedException {
        List<String> line = new ArrayList<>(List.of("cmd", "/c"));
        line.addAll(List.of(command));
        Process process = new ProcessBuilder(line)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor()).isZero();
    }
}
