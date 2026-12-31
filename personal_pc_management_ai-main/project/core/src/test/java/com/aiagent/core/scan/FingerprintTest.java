package com.aiagent.core.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FingerprintTest {

    private static final Instant TIME = Instant.parse("2026-01-02T03:04:05.1234567Z");

    @TempDir
    Path tempDir;

    Path root;

    @BeforeEach
    void setUp() throws IOException {
        root = createTree("root");
    }

    @Test
    void 같은_정보이면_위치와_탐색_시각이_달라도_지문이_같다() throws IOException {
        Fingerprint first = scan();

        assertThat(scan()).isEqualTo(first);
        assertThat(scan(createTree("copy"), path -> ScanDecision.GENERAL)).isEqualTo(first);
        assertThat(List.of(first.metadataHash(), first.directMetadataHash(), first.coverageHash()))
                .doesNotHaveDuplicates().allMatch(hash -> hash.matches("[0-9a-f]{64}"));
    }

    @Test
    void 항목의_탐색_순서가_달라도_지문이_같다() {
        FingerprintBuilder builder = new FingerprintBuilder(100);
        List<ScannedEntry> entries = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            entries.add(file(builder, "f" + i, i));
        }
        FingerprintBuilder.Children forward = builder.new Children();
        entries.forEach(forward::add);
        Collections.reverse(entries);
        FingerprintBuilder.Children backward = builder.new Children();
        entries.forEach(backward::add);

        assertThat(builder.directory(forward)).isEqualTo(builder.directory(backward));
    }

    @Test
    void 이름과_크기의_경계가_달라지면_지문도_다르다() {
        FingerprintBuilder builder = new FingerprintBuilder(100);

        assertThat(file(builder, "a1", 2).fingerprint()).isNotEqualTo(file(builder, "a", 12).fingerprint());
        assertThat(builder.file("a", ScanEntryType.FILE, 0, TIME))
                .isNotEqualTo(builder.file("a", ScanEntryType.LINK, 0, TIME));
    }

    @Test
    void 직속_파일의_크기가_바뀌면_직속과_전체_지문이_바뀐다() throws IOException {
        Fingerprint before = scan();
        write(root.resolve("a.txt"), 11);

        assertChanged(before, scan(), true);
    }

    @Test
    void 직속_파일의_수정_시각만_바뀌어도_직속과_전체_지문이_바뀐다() throws IOException {
        Fingerprint before = scan();
        // NTFS 시각의 최소 단위인 100ns 차이
        setTime(root.resolve("a.txt"), TIME.plusNanos(100));

        assertChanged(before, scan(), true);
    }

    @Test
    void 깊은_하위_파일이_바뀌면_전체_지문만_바뀐다() throws IOException {
        Fingerprint before = scan();
        write(root.resolve("sub/deep/c.txt"), 31);
        freezeDirectories(root);

        assertChanged(before, scan(), false);
    }

    @Test
    void 깊은_하위에서_파일을_만들거나_지우면_전체_지문만_바뀐다() throws IOException {
        Fingerprint before = scan();
        write(root.resolve("sub/deep/new.txt"), 0);
        freezeDirectories(root);
        assertChanged(before, scan(), false);

        Files.delete(root.resolve("sub/deep/new.txt"));
        freezeDirectories(root);
        assertThat(scan()).isEqualTo(before);

        Files.delete(root.resolve("sub/deep/c.txt"));
        freezeDirectories(root);
        assertChanged(before, scan(), false);
    }

    @Test
    void 직속_디렉토리를_만들거나_지우면_직속_지문도_바뀐다() throws IOException {
        Fingerprint before = scan();
        Files.createDirectory(root.resolve("new"));
        freezeDirectories(root);
        assertChanged(before, scan(), true);

        Files.delete(root.resolve("new"));
        freezeDirectories(root);
        assertThat(scan()).isEqualTo(before);
    }

    @Test
    void 직속_디렉토리의_수정_시각은_직속_지문에_반영하지_않는다() throws IOException {
        Fingerprint before = scan();
        setTime(root.resolve("sub"), TIME.plusSeconds(1));

        assertChanged(before, scan(), false);
    }

    @Test
    void 같은_이름의_파일이_디렉토리로_바뀌면_지문이_바뀐다() throws IOException {
        Fingerprint before = scan();
        Files.delete(root.resolve("a.txt"));
        Files.createDirectory(root.resolve("a.txt"));
        freezeDirectories(root);

        assertChanged(before, scan(), true);
    }

    @Test
    void 보호_제외_대상이_달라지면_관찰_범위_지문이_바뀐다() throws IOException {
        Fingerprint full = scan();
        Fingerprint deepExcluded = scan(root, exclude("deep"));
        Fingerprint subExcluded = scan(root, exclude("sub"));

        assertThat(List.of(full.coverageHash(), deepExcluded.coverageHash(), subExcluded.coverageHash()))
                .doesNotHaveDuplicates();
        assertThat(deepExcluded.directMetadataHash()).isEqualTo(full.directMetadataHash());
        assertThat(scan(root, exclude("deep"))).isEqualTo(deepExcluded);
    }

    @Test
    void 제외된_보호_디렉토리_내부의_변경은_상위_지문에_영향을_주지_않는다() throws IOException {
        Fingerprint before = scan(root, exclude("deep"));
        write(root.resolve("sub/deep/c.txt"), 99);
        setTime(root.resolve("sub/deep"), TIME.plusSeconds(9));

        assertThat(scan(root, exclude("deep"))).isEqualTo(before);
    }

    @Test
    void 제외된_보호_디렉토리_자체와_불완전한_탐색에는_지문이_없다() {
        assertThat(scan(root, path -> ScanDecision.PROTECTED_EXCLUDE)).isNull();

        List<ScannedEntry> entries = new ArrayList<>();
        ScanSummary cancelled = new FileScanner().scan(root, path -> ScanDecision.GENERAL, () -> !entries.isEmpty(),
                entries::add);
        assertThat(cancelled.root().fingerprint()).isNull();
    }

    private static void assertChanged(Fingerprint before, Fingerprint after, boolean directChanged) {
        assertThat(after.metadataHash()).isNotEqualTo(before.metadataHash());
        assertThat(after.directMetadataHash().equals(before.directMetadataHash())).isNotEqualTo(directChanged);
        assertThat(after.coverageHash()).isEqualTo(before.coverageHash());
    }

    private static ScanPolicy exclude(String name) {
        return path -> path.endsWith(name) ? ScanDecision.PROTECTED_EXCLUDE : ScanDecision.GENERAL;
    }

    private Fingerprint scan() {
        return scan(root, path -> ScanDecision.GENERAL);
    }

    private static Fingerprint scan(Path start, ScanPolicy policy) {
        return new FileScanner().scan(start, policy, () -> false, entry -> { }).root().fingerprint();
    }

    private static ScannedEntry file(FingerprintBuilder builder, String name, long size) {
        return new ScannedEntry(Path.of(name), ScanEntryType.FILE, size, TIME, TIME, ProtectionStatus.GENERAL,
                ScanStatus.SUCCESS, CoverageStatus.COMPLETE, 0, null,
                builder.file(name, ScanEntryType.FILE, size, TIME));
    }

    /** 모든 수정 시각이 고정된 같은 구조의 디렉토리를 만든다. */
    private Path createTree(String name) throws IOException {
        Path tree = tempDir.resolve(name);
        Files.createDirectories(tree.resolve("sub/deep"));
        write(tree.resolve("a.txt"), 10);
        write(tree.resolve("sub/b.txt"), 20);
        write(tree.resolve("sub/deep/c.txt"), 30);
        freezeDirectories(tree);
        return tree;
    }

    private static void write(Path file, int size) throws IOException {
        Files.write(file, new byte[size]);
        setTime(file, TIME);
    }

    /** 확인하려는 변경 외에 디렉토리 수정 시각이 함께 바뀌지 않게 한다. */
    private static void freezeDirectories(Path tree) throws IOException {
        try (var paths = Files.walk(tree)) {
            for (Path path : paths.filter(Files::isDirectory).toList()) {
                setTime(path, TIME);
            }
        }
    }

    private static void setTime(Path path, Instant time) throws IOException {
        Files.setLastModifiedTime(path, FileTime.from(time));
    }
}
