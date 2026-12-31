package com.aiagent.core.scan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class FileScannerTest {

    private static final ScanPolicy GENERAL = path -> ScanDecision.GENERAL;

    @TempDir
    Path tempDir;

    Path root;
    final List<ScannedEntry> entries = new ArrayList<>();
    final List<Path> discarded = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createDirectory(tempDir.toRealPath().resolve("root"));
    }

    @Test
    void 파일과_디렉토리의_메타데이터를_수집한다() throws IOException {
        Path file = write("a.txt", 10);
        Instant modifiedAt = Instant.parse("2026-01-02T03:04:05Z");
        Files.setLastModifiedTime(file, FileTime.from(modifiedAt));
        directory("sub");

        ScanSummary summary = scan(GENERAL);

        assertThat(entry(file).type()).isEqualTo(ScanEntryType.FILE);
        assertThat(entry(file).sizeBytes()).isEqualTo(10);
        assertThat(entry(file).modifiedAt()).isEqualTo(modifiedAt);
        assertThat(entry(file).collectedAt()).isNotNull();
        assertThat(entry(root.resolve("sub")).type()).isEqualTo(ScanEntryType.DIRECTORY);
        assertThat(summary.root()).isEqualTo(entry(root));
        assertThat(summary.fileCount()).isEqualTo(1);
        assertThat(summary.directoryCount()).isEqualTo(2);
        assertThat(summary.failureCount()).isZero();
        assertThat(summary.cancelled()).isFalse();
    }

    @Test
    void 빈_디렉토리의_용량은_완전한_0이다() {
        ScannedEntry result = scan(GENERAL).root();

        assertThat(result.sizeBytes()).isZero();
        assertThat(result.isSizeComplete()).isTrue();
        assertStatus(result, ScanStatus.SUCCESS, CoverageStatus.COMPLETE);
    }

    @Test
    void 디렉토리마다_전체_하위_파일_용량을_합산한다() throws IOException {
        write("a.txt", 1);
        write("sub/b.txt", 20);
        write("sub/deep/c.txt", 300);
        write("other/d.txt", 4000);

        scan(GENERAL);

        assertThat(entry(root.resolve("sub/deep")).sizeBytes()).isEqualTo(300);
        assertThat(entry(root.resolve("sub")).sizeBytes()).isEqualTo(320);
        assertThat(entry(root.resolve("other")).sizeBytes()).isEqualTo(4000);
        assertThat(entry(root).sizeBytes()).isEqualTo(4321);
        assertThat(entries).allMatch(ScannedEntry::isSizeComplete);
    }

    @Test
    void 하위_항목은_상위_디렉토리보다_먼저_전달된다() throws IOException {
        write("sub/a.txt", 1);

        scan(GENERAL);

        assertThat(entries).extracting(ScannedEntry::path)
                .containsExactly(root.resolve("sub/a.txt"), root.resolve("sub"), root);
    }

    @Test
    void 매우_깊은_디렉토리도_탐색한다() throws IOException {
        Path deep = root;
        for (int i = 0; i < 300; i++) {
            deep = Files.createDirectory(deep.resolve("d"));
        }
        Files.write(deep.resolve("a.txt"), new byte[7]);

        assertThat(scan(GENERAL).root().sizeBytes()).isEqualTo(7);
        assertThat(entries).hasSize(302).allMatch(ScannedEntry::isSizeComplete);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 접근_실패한_디렉토리가_있어도_나머지를_탐색하고_불완전함을_표시한다() throws IOException {
        write("denied/hidden.txt", 100);
        write("ok/a.txt", 5);

        ScanSummary summary = withListingDenied(root.resolve("denied"), () -> scan(GENERAL));

        ScannedEntry denied = entry(root.resolve("denied"));
        assertThat(denied.type()).isEqualTo(ScanEntryType.DIRECTORY);
        assertThat(denied.issue()).isEqualTo(ScanIssue.ACCESS_DENIED);
        assertThat(denied.sizeBytes()).isNull();
        assertStatus(denied, ScanStatus.FAILED, CoverageStatus.UNEXPECTED_MISSING);
        assertThat(entry(root.resolve("ok")).isSizeComplete()).isTrue();
        assertThat(summary.root().sizeBytes()).isEqualTo(5);
        assertThat(summary.root().isSizeComplete()).isFalse();
        assertStatus(summary.root(), ScanStatus.PARTIAL_SUCCESS, CoverageStatus.UNEXPECTED_MISSING);
        assertThat(summary.failureCount()).isEqualTo(1);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 확인한_용량이_없으면_0이_아니라_미확인이다() throws IOException {
        directory("denied");

        ScanSummary summary = withListingDenied(root.resolve("denied"), () -> scan(GENERAL));

        assertThat(summary.root().sizeBytes()).isNull();
        assertStatus(summary.root(), ScanStatus.PARTIAL_SUCCESS, CoverageStatus.UNEXPECTED_MISSING);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 보호_대상의_접근_실패는_누락이_아니라_보호_제외이다() throws IOException {
        directory("denied");
        write("a.txt", 5);
        ScanPolicy policy = path -> path.endsWith("denied") ? ScanDecision.PROTECTED : ScanDecision.GENERAL;

        ScanSummary summary = withListingDenied(root.resolve("denied"), () -> scan(policy));

        assertThat(entry(root.resolve("denied")).issue()).isEqualTo(ScanIssue.ACCESS_DENIED);
        assertStatus(entry(root.resolve("denied")), ScanStatus.SUCCESS, CoverageStatus.PROTECTED_EXCLUDED);
        assertThat(summary.root().sizeBytes()).isEqualTo(5);
        assertThat(summary.root().excludedProtectedCount()).isEqualTo(1);
        assertStatus(summary.root(), ScanStatus.SUCCESS, CoverageStatus.PROTECTED_EXCLUDED);
    }

    @Test
    void 존재하지_않는_경로는_접근_실패가_아니라_부재로_구분한다() {
        ScanSummary summary = scan(root.resolve("none/child"), GENERAL);

        assertThat(summary.root().issue()).isEqualTo(ScanIssue.NOT_FOUND);
        assertThat(summary.root().isAbsenceConfirmed()).isTrue();
        assertThat(summary.root().fingerprint()).isNull();
        assertThat(summary.root().sizeBytes()).isNull();
        assertStatus(summary.root(), ScanStatus.SUCCESS, CoverageStatus.COMPLETE);
        assertThat(summary.failureCount()).isZero();
        assertThat(summary.directoryCount()).isZero();
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 연결되지_않은_드라이브는_부재로_단정하지_않는다() {
        Path drive = IntStream.rangeClosed('D', 'Z').mapToObj(letter -> Path.of((char) letter + ":\\"))
                .filter(Files::notExists).findFirst().orElseThrow();

        ScannedEntry result = scan(drive.resolve("data"), GENERAL).root();

        assertThat(result.issue()).isEqualTo(ScanIssue.IO_ERROR);
        assertStatus(result, ScanStatus.FAILED, CoverageStatus.UNEXPECTED_MISSING);
    }

    @Test
    void 탐색_도중_사라진_파일이_있는_디렉토리는_다시_조회해_완전한_결과를_만든다() throws IOException {
        Path removed = write("sub/removed.txt", 100);
        write("sub/kept.txt", 5);
        write("other.txt", 1);

        // 목록에서 발견된 뒤 메타데이터를 읽기 직전에 삭제된다.
        ScanSummary summary = scan(vanishing(removed));

        assertThat(discarded).containsExactly(root.resolve("sub"));
        assertThat(entries).extracting(ScannedEntry::path).doesNotContain(removed).hasSize(4);
        assertThat(summary.root().sizeBytes()).isEqualTo(6);
        assertThat(summary.root().isSizeComplete()).isTrue();
        assertThat(summary.root().fingerprint()).isNotNull();
        assertThat(summary.fileCount()).isEqualTo(2);
        assertThat(summary.failureCount()).isZero();
    }

    @Test
    void 계속_사라지는_파일은_정해진_횟수만_다시_조회하고_삭제로_확정하지_않는다() throws IOException {
        Path removed = write("sub/removed.txt", 100);
        write("sub/kept.txt", 5);
        AtomicInteger listings = new AtomicInteger();

        ScanSummary summary = scan(path -> {
            if (path.equals(removed)) {
                listings.incrementAndGet();
                delete(path);
            } else if (path.equals(root.resolve("sub")) && Files.notExists(removed)) {
                createFile(removed);
            }
            return ScanDecision.GENERAL;
        });

        // 최초 조회 1회와 재조회 2회. 직접 상위가 아닌 root는 다시 조회하지 않는다.
        assertThat(listings).hasValue(3);
        assertThat(entry(removed).issue()).isEqualTo(ScanIssue.NOT_FOUND);
        assertThat(entry(removed).isAbsenceConfirmed()).isFalse();
        assertStatus(entry(removed), ScanStatus.FAILED, CoverageStatus.UNEXPECTED_MISSING);
        assertThat(entry(root.resolve("sub")).sizeBytes()).isEqualTo(5);
        assertStatus(summary.root(), ScanStatus.PARTIAL_SUCCESS, CoverageStatus.UNEXPECTED_MISSING);
        assertThat(summary.root().fingerprint()).isNull();
        assertThat(summary.failureCount()).isEqualTo(1);
    }

    @Test
    void 전체_재조회_횟수와_큰_디렉토리의_재조회를_제한한다() throws IOException {
        Path removed = write("a/removed.txt", 1);
        write("a/kept.txt", 1);

        scan(new FileScanner(new ScanLimits(2, 0, 100, 100)), root, vanishing(removed));
        assertThat(discarded).isEmpty();

        createFile(removed);
        scan(new FileScanner(new ScanLimits(2, 100, 1, 100)), root, vanishing(removed));
        assertThat(discarded).isEmpty();
    }

    @Test
    void 지문_보관_한도를_넘으면_용량은_유지하고_지문만_만들지_않는다() throws IOException {
        write("small/a.txt", 1);
        for (int i = 0; i < 5; i++) {
            write("wide/" + i + ".txt", 1);
        }

        ScanSummary summary = scan(new FileScanner(new ScanLimits(0, 0, 0, 4)), root, GENERAL);

        assertThat(entry(root.resolve("small")).fingerprint()).isNotNull();
        assertThat(entry(root.resolve("wide")).fingerprint()).isNull();
        assertThat(summary.root().fingerprint()).isNull();
        assertThat(summary.root().sizeBytes()).isEqualTo(6);
        assertThat(summary.root().isSizeComplete()).isTrue();
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 경로_하나를_조회하면_부재와_유형과_실제_이름을_확인한다() throws Exception {
        Path file = write("Sub/a.txt", 1);
        Path link = root.resolve("link");
        junction(link, root.resolve("Sub"));
        FileScanner scanner = new FileScanner();

        assertThat(scanner.probe(file, GENERAL)).isEqualTo(new PathProbe(file, ScanEntryType.FILE, null));
        assertThat(scanner.probe(root.resolve("sub"), GENERAL).path()).hasToString(root.resolve("Sub").toString());
        assertThat(scanner.probe(link, GENERAL).type()).isEqualTo(ScanEntryType.LINK);
        assertThat(scanner.probe(root.resolve("none/x"), GENERAL).issue()).isEqualTo(ScanIssue.NOT_FOUND);
        // 링크를 거친 조회로는 존재도 부재도 확인하지 않는다.
        assertThat(scanner.probe(link.resolve("a.txt"), GENERAL).issue()).isEqualTo(ScanIssue.REPLACED);
        assertThat(scanner.probe(link.resolve("none"), GENERAL).issue()).isEqualTo(ScanIssue.REPLACED);
        assertThat(scanner.probe(file, path -> ScanDecision.OUT_OF_SCOPE).issue()).isEqualTo(ScanIssue.OUT_OF_SCOPE);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 이름이_점으로_끝나는_파일은_부재나_다른_파일로_오인하지_않는다() throws Exception {
        String source = write("name", 5).toString();
        // 확장 경로를 사용해야 끝의 점이 유지된다.
        List<String> files = List.of("\\\\?\\" + root + "\\name.", "\\\\?\\" + root + "\\alone.");
        for (String file : files) {
            run("copy", source, file);
        }
        try {
            ScanSummary summary = scan(GENERAL);

            assertThat(entries).filteredOn(e -> e.issue() == ScanIssue.UNSUPPORTED_NAME).hasSize(2);
            assertThat(summary.root().sizeBytes()).isEqualTo(5);
            assertThat(summary.root().isSizeComplete()).isFalse();
        } finally {
            for (String file : files) {
                run("del", file);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 접합점으로_범위를_벗어나거나_순환하지_않는다() throws Exception {
        Path outside = Files.createDirectory(root.resolveSibling("outside"));
        Files.write(outside.resolve("secret.txt"), new byte[100]);
        write("sub/a.txt", 5);
        junction(root.resolve("escape"), outside);
        junction(root.resolve("sub/loop"), root);
        Path removedTarget = Files.createDirectory(root.resolveSibling("removed"));
        junction(root.resolve("dangling"), removedTarget);
        Files.delete(removedTarget);

        ScanSummary summary = scan(GENERAL);

        assertThat(entries).hasSize(6);
        assertThat(entries).filteredOn(e -> e.type() == ScanEntryType.LINK).extracting(ScannedEntry::path)
                .containsExactlyInAnyOrder(root.resolve("escape"), root.resolve("sub/loop"), root.resolve("dangling"));
        assertThat(summary.root().sizeBytes()).isEqualTo(5);
        assertThat(summary.root().isSizeComplete()).isTrue();
    }

    @Test
    void 심볼릭_링크로_범위를_벗어나거나_순환하지_않는다() throws IOException {
        Path outside = Files.createDirectory(root.resolveSibling("outside"));
        Path secret = Files.write(outside.resolve("secret.txt"), new byte[100]);
        write("a.txt", 5);
        try {
            Files.createSymbolicLink(root.resolve("escape"), outside);
            Files.createSymbolicLink(root.resolve("file"), secret);
            Files.createSymbolicLink(root.resolve("loop"), root);
        } catch (IOException e) {
            assumeTrue(false, "심볼릭 링크를 만들 권한이 없음: " + e.getMessage());
        }

        ScanSummary summary = scan(GENERAL);

        assertThat(entries).hasSize(5);
        assertThat(entries).filteredOn(e -> e.type() == ScanEntryType.LINK).hasSize(3);
        assertThat(summary.root().sizeBytes()).isEqualTo(5);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void Windows_기본_심볼릭_링크를_따라가지_않는다() {
        // 링크를 만들 권한이 없어도 확인할 수 있도록 Windows가 만들어 둔 링크(→ C:\ProgramData)를 읽기만 한다.
        Path users = Path.of("C:\\Users");
        Path link = users.resolve("All Users");
        assumeTrue(Files.isSymbolicLink(link));

        scan(users, path -> path.equals(users) || path.equals(link) ? ScanDecision.GENERAL
                : ScanDecision.PROTECTED_EXCLUDE);

        assertThat(entry(link).type()).isEqualTo(ScanEntryType.LINK);
        assertThat(entry(link).sizeBytes()).isZero();
        assertThat(entries).noneMatch(e -> link.equals(e.path().getParent()));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 목록을_읽는_동안_접합점으로_바뀐_디렉토리는_완전하다고_보지_않는다() throws Exception {
        Path outside = Files.createDirectory(root.resolveSibling("outside"));
        Files.write(outside.resolve("a.txt"), new byte[100]);
        Path swapped = directory("sub");
        Path file = write("sub/a.txt", 5);

        ScanSummary summary = scan(path -> {
            if (path.equals(file)) {
                replaceWithJunction(swapped, outside);
            }
            return ScanDecision.GENERAL;
        });

        assertThat(entry(swapped).issue()).isEqualTo(ScanIssue.REPLACED);
        assertThat(entry(swapped).sizeBytes()).isNull();
        assertThat(discarded).containsExactly(swapped);
        assertThat(entry(swapped).fingerprint()).isNull();
        assertThat(summary.root().isSizeComplete()).isFalse();
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 상위가_접합점으로_바뀌면_바깥의_같은_이름_디렉토리를_탐색하지_않는다() throws Exception {
        Path outside = Files.createDirectory(root.resolveSibling("outside"));
        Files.write(Files.createDirectory(outside.resolve("child")).resolve("secret.txt"), new byte[100]);
        Path swapped = directory("sub");
        Path child = directory("sub/child");

        // 폐기 신호를 무시하고 전달된 모든 항목을 확인한다.
        new FileScanner().scan(root, path -> {
            if (path.equals(child)) {
                replaceWithJunction(swapped, outside);
            }
            return ScanDecision.GENERAL;
        }, () -> false, entries::add);

        assertThat(entry(child).scanStatus()).isEqualTo(ScanStatus.FAILED);
        assertThat(entries).noneMatch(e -> e.path().endsWith("secret.txt"));
    }

    @Test
    void 다른_프로그램이_쓰고_있는_파일도_현재_크기로_합산한다() throws IOException {
        Path file = root.resolve("open.log");
        try (var channel = Files.newByteChannel(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[1000]));

            // Windows 목록에 포함된 크기는 파일을 닫기 전까지 0일 수 있다.
            assertThat(scan(GENERAL).root().sizeBytes()).isEqualTo(1000);
        }
    }

    @Test
    void 정책이_범위_밖으로_판정한_항목은_조회하지_않고_상위를_불완전하게_표시한다() throws IOException {
        Path blocked = write("blocked.txt", 100);

        ScanSummary summary = scan(path -> path.equals(blocked) ? ScanDecision.OUT_OF_SCOPE : ScanDecision.GENERAL);

        assertThat(entry(blocked).issue()).isEqualTo(ScanIssue.OUT_OF_SCOPE);
        assertThat(entry(blocked).modifiedAt()).isNull();
        assertStatus(entry(blocked), ScanStatus.NOT_SCANNED, CoverageStatus.UNOBSERVED);
        assertStatus(summary.root(), ScanStatus.PARTIAL_SUCCESS, CoverageStatus.UNEXPECTED_MISSING);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 시작_경로가_접합점이면_실제_경로에도_정책을_적용한다() throws Exception {
        Path target = directory("protected");
        write("protected/a.txt", 5);
        Path link = root.resolveSibling("link");
        junction(link, target);

        ScannedEntry result = scan(link,
                path -> path.equals(target) ? ScanDecision.PROTECTED_EXCLUDE : ScanDecision.GENERAL).root();

        assertThat(result.path()).isEqualTo(target);
        assertThat(result.coverageStatus()).isEqualTo(CoverageStatus.PROTECTED_EXCLUDED);
        assertThat(entries).hasSize(1);
    }

    @Test
    void 제외된_보호_디렉토리는_하위를_탐색하지_않는다() throws IOException {
        write("system/a.txt", 100);
        write("b.txt", 5);

        ScanSummary summary = scan(
                path -> path.endsWith("system") ? ScanDecision.PROTECTED_EXCLUDE : ScanDecision.GENERAL);

        ScannedEntry system = entry(root.resolve("system"));
        assertThat(system.sizeBytes()).isNull();
        assertThat(system.protectionStatus()).isEqualTo(ProtectionStatus.PROTECTED);
        assertStatus(system, ScanStatus.SUCCESS, CoverageStatus.PROTECTED_EXCLUDED);
        assertThat(entries).hasSize(3);
        assertThat(summary.root().sizeBytes()).isEqualTo(5);
        assertThat(summary.root().isSizeComplete()).isFalse();
        assertThat(summary.root().excludedProtectedCount()).isEqualTo(1);
    }

    @Test
    void 조회가_허용된_보호_디렉토리는_용량을_합산하고_하위도_보호_대상으로_표시한다() throws IOException {
        write("system/a.txt", 100);

        ScanSummary summary = scan(path -> path.endsWith("system") ? ScanDecision.PROTECTED : ScanDecision.GENERAL);

        assertThat(entry(root.resolve("system/a.txt")).protectionStatus()).isEqualTo(ProtectionStatus.PROTECTED);
        assertThat(summary.root().protectionStatus()).isEqualTo(ProtectionStatus.GENERAL);
        assertThat(summary.root().sizeBytes()).isEqualTo(100);
        assertThat(summary.root().isSizeComplete()).isTrue();
    }

    @Test
    void 중단하면_새_항목을_탐색하지_않고_상위_디렉토리를_불완전하게_표시한다() throws IOException {
        for (int i = 0; i < 5; i++) {
            write("sub/" + i + ".txt", 10);
        }

        ScanSummary summary = new FileScanner().scan(root, GENERAL, () -> entries.size() >= 2, entries::add);

        assertThat(summary.cancelled()).isTrue();
        assertThat(summary.fileCount()).isEqualTo(2);
        assertThat(entries).hasSize(4);
        assertThat(entries.subList(2, 4)).extracting(ScannedEntry::path).containsExactly(root.resolve("sub"), root);
        assertThat(entries.subList(2, 4)).allSatisfy(e -> {
            assertThat(e.sizeBytes()).isEqualTo(20);
            assertStatus(e, ScanStatus.PARTIAL_SUCCESS, CoverageStatus.UNEXPECTED_MISSING);
        });
    }

    @Test
    void 시작_전에_중단하면_미탐색으로_표시한다() {
        ScanSummary summary = new FileScanner().scan(root, GENERAL, () -> true, entries::add);

        assertThat(summary.cancelled()).isTrue();
        assertStatus(summary.root(), ScanStatus.NOT_SCANNED, CoverageStatus.UNOBSERVED);
    }

    @Test
    void 항목_처리_중_예외가_나면_열린_디렉토리를_닫고_예외를_전달한다() throws IOException {
        write("sub/a.txt", 1);

        assertThatThrownBy(() -> new FileScanner().scan(root, GENERAL, () -> false, e -> {
            throw new IllegalStateException("저장 실패");
        })).isInstanceOf(IllegalStateException.class);

        delete(root.resolve("sub/a.txt"));
        delete(root.resolve("sub"));
        assertThat(root.resolve("sub")).doesNotExist();
    }

    private ScanSummary scan(ScanPolicy policy) {
        return scan(root, policy);
    }

    private ScanSummary scan(Path start, ScanPolicy policy) {
        return scan(new FileScanner(), start, policy);
    }

    private ScanSummary scan(FileScanner scanner, Path start, ScanPolicy policy) {
        return scanner.scan(start, policy, () -> false, new ScanListener() {
            @Override
            public void onEntry(ScannedEntry entry) {
                entries.add(entry);
            }

            @Override
            public void onDiscard(Path directory) {
                discarded.add(directory);
                entries.removeIf(e -> !e.path().equals(directory) && e.path().startsWith(directory));
            }
        });
    }

    /** 검사 직후 파일이 사라지는 상황을 만드는 정책 */
    private static ScanPolicy vanishing(Path file) {
        return path -> {
            if (path.equals(file) && Files.exists(path)) {
                delete(path);
            }
            return ScanDecision.GENERAL;
        };
    }

    private ScannedEntry entry(Path path) {
        assertThat(entries).filteredOn(e -> e.path().equals(path)).as(path.toString()).hasSize(1);
        return entries.stream().filter(e -> e.path().equals(path)).findFirst().orElseThrow();
    }

    private static void assertStatus(ScannedEntry entry, ScanStatus scan, CoverageStatus coverage) {
        assertThat(entry.scanStatus()).isEqualTo(scan);
        assertThat(entry.coverageStatus()).isEqualTo(coverage);
    }

    private Path directory(String name) throws IOException {
        return Files.createDirectories(root.resolve(name));
    }

    private Path write(String name, int size) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.write(file, new byte[size]);
    }

    private static void createFile(Path path) {
        try {
            Files.write(path, new byte[1]);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path path) {
        try {
            Files.delete(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void replaceWithJunction(Path directory, Path target) {
        try {
            Files.move(directory, directory.resolveSibling("moved"));
            junction(directory, target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 관리자 권한 없이 만들 수 있는 Windows 접합점을 만든다. */
    private static void junction(Path link, Path target) throws IOException, InterruptedException {
        run("mklink", "/J", link.toString(), target.toString());
    }

    private static void run(String... command) throws IOException, InterruptedException {
        List<String> line = new ArrayList<>(List.of("cmd", "/c"));
        line.addAll(List.of(command));
        Process process = new ProcessBuilder(line)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor()).isZero();
    }

    /** 디렉토리의 목록 조회 권한을 막고 실행한 뒤 원래 권한으로 되돌린다. */
    private static ScanSummary withListingDenied(Path directory, Supplier<ScanSummary> action)
            throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class);
        List<AclEntry> original = view.getAcl();
        List<AclEntry> denied = new ArrayList<>(original);
        denied.add(0, AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(view.getOwner())
                .setPermissions(AclEntryPermission.LIST_DIRECTORY).build());
        view.setAcl(denied);
        try {
            return action.get();
        } finally {
            view.setAcl(original);
        }
    }
}
