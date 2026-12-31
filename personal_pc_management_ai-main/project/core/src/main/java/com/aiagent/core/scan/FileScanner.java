package com.aiagent.core.scan;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.function.BooleanSupplier;

import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;

/**
 * 디렉토리와 전체 하위 항목의 메타데이터를 순차 탐색한다. 파일 내용은 읽지 않고 파일 시스템을 변경하지 않는다.
 *
 * <p>항목은 발견 즉시 전달하고 보관하지 않는다. 메모리에는 탐색 중인 디렉토리들과 지문 계산에 필요한
 * 그 직속 항목의 해시만 남는다.
 */
public final class FileScanner {

    private final ScanLimits limits;

    public FileScanner() {
        this(ScanLimits.DEFAULT);
    }

    FileScanner(ScanLimits limits) {
        this.limits = limits;
    }

    /**
     * 시작 경로와 전체 하위 항목을 탐색한다.
     *
     * <p>시작 경로가 링크이면 실제 경로로 바꿔 탐색하며, 하위에서 만난 링크는 따라가지 않는다.
     * 시작 경로는 지정된 경로와 실제 경로를 모두 policy로 검사한다.
     *
     * <p>항목이 탐색 도중 사라지거나 일시적인 입출력 오류가 난 디렉토리는 정해진 횟수 안에서 다시 조회한다.
     * 접근 거부는 반복해도 해결되지 않으므로 다시 조회하지 않는다.
     *
     * @param root 탐색 시작 경로
     * @param policy 항목마다 접근 전에 호출할 보호 정책
     * @param cancelRequested 중단이 요청되었으면 true. 항목마다 확인한다
     * @param listener 항목을 받을 대상
     * @return 탐색 전체의 결과
     */
    public ScanSummary scan(Path root, ScanPolicy policy, BooleanSupplier cancelRequested,
            ScanListener listener) {
        return new Scan(limits, policy, cancelRequested, listener).run(root.toAbsolutePath().normalize());
    }

    /**
     * 하위를 탐색하지 않고 경로 하나의 존재와 유형만 확인한다. 링크는 따라가지 않는다.
     *
     * @param path 확인할 경로. 저장된 실제 경로여야 한다
     * @param policy 조회 전에 호출할 정책
     * @return 조회 결과
     */
    public PathProbe probe(Path path, ScanPolicy policy) {
        if (policy.inspect(path) == ScanDecision.OUT_OF_SCOPE) {
            return new PathProbe(path, ScanEntryType.UNKNOWN, ScanIssue.OUT_OF_SCOPE);
        }
        try {
            requireAddressable(path);
            BasicFileAttributes attributes = readAttributes(path);
            if (path.getParent() != null && !path.getParent().toRealPath().equals(path.getParent())) {
                throw new ReplacedException();
            }
            return new PathProbe(path.toRealPath(LinkOption.NOFOLLOW_LINKS), typeOf(path, attributes), null);
        } catch (IOException e) {
            ScanIssue issue = issueOf(path, e);
            if (issue == ScanIssue.NOT_FOUND && !isReachedWithoutLink(path)) {
                issue = ScanIssue.REPLACED;
            }
            return new PathProbe(path, ScanEntryType.UNKNOWN, issue);
        }
    }

    /** 탐색 한 번의 진행 상태 */
    private static final class Scan {

        private final ScanPolicy policy;
        private final BooleanSupplier cancelRequested;
        private final ScanListener listener;
        // 깊은 디렉토리에서 호출 스택이 넘치지 않도록 재귀 대신 사용한다.
        private final Deque<OpenDirectory> stack = new ArrayDeque<>();
        private final FingerprintBuilder fingerprints;
        private final ScanLimits limits;

        private boolean cancelled;
        private int retries;
        private Counts total;
        private ScannedEntry last;

        Scan(ScanLimits limits, ScanPolicy policy, BooleanSupplier cancelRequested, ScanListener listener) {
            this.limits = limits;
            this.fingerprints = new FingerprintBuilder(limits.fingerprintEntries());
            this.policy = policy;
            this.cancelRequested = cancelRequested;
            this.listener = listener;
        }

        ScanSummary run(Path root) {
            try {
                start(root);
                while (!stack.isEmpty()) {
                    step();
                }
            } finally {
                stack.forEach(OpenDirectory::close);
            }
            // 시작 경로는 항상 마지막에 전달된다.
            return new ScanSummary(last, cancelled, total.files, total.directories, total.failures);
        }

        private void start(Path root) {
            if (cancelRequested.getAsBoolean()) {
                cancelled = true;
                emit(new ScannedEntry(root, ScanEntryType.UNKNOWN, null, null, Instant.now(), ProtectionStatus.UNKNOWN,
                        ScanStatus.NOT_SCANNED, CoverageStatus.UNOBSERVED, 0, null, null));
                return;
            }
            ScanDecision decision = policy.inspect(root);
            if (decision == ScanDecision.OUT_OF_SCOPE) {
                emitOutOfScope(root);
                return;
            }
            Path realRoot;
            try {
                realRoot = root.toRealPath();
            } catch (IOException e) {
                if (issueOf(root, e) == ScanIssue.NOT_FOUND) {
                    emit(new ScannedEntry(root, ScanEntryType.UNKNOWN, null, null, Instant.now(),
                            decision.protectionStatus(), ScanStatus.SUCCESS, CoverageStatus.COMPLETE, 0,
                            ScanIssue.NOT_FOUND, null));
                } else {
                    emitFailure(root, ScanEntryType.UNKNOWN, null, decision.protectionStatus(), e);
                }
                return;
            }
            visit(realRoot, decision.stricter(policy.inspect(realRoot)), 0);
        }

        /** 현재 디렉토리에서 항목 하나를 처리한다. 남은 항목이 없으면 디렉토리를 마무리한다. */
        private void step() {
            OpenDirectory directory = stack.peek();
            if (cancelled || cancelRequested.getAsBoolean()) {
                cancelled = true;
                directory.missing = true;
                finish(directory);
                return;
            }
            Path child = null;
            try {
                if (directory.paths.hasNext()) {
                    child = directory.paths.next();
                }
            } catch (DirectoryIteratorException e) {
                directory.listingFailure = e.getCause();
            }
            if (child == null) {
                finish(directory);
            } else {
                visit(child, policy.inspect(child), 0);
            }
        }

        /** @param attempt 같은 디렉토리를 다시 조회한 횟수 */
        private void visit(Path path, ScanDecision decision, int attempt) {
            if (decision == ScanDecision.OUT_OF_SCOPE) {
                emitOutOfScope(path);
                return;
            }
            OpenDirectory parent = stack.peek();
            // 보호 디렉토리의 하위 항목은 정책이 따로 지정하지 않아도 보호 대상이다.
            ProtectionStatus protection = parent != null && parent.protection == ProtectionStatus.PROTECTED
                    ? ProtectionStatus.PROTECTED : decision.protectionStatus();
            ScanEntryType type = ScanEntryType.UNKNOWN;
            Instant modifiedAt = null;
            try {
                requireAddressable(path);
                BasicFileAttributes attributes = readAttributes(path);
                modifiedAt = attributes.lastModifiedTime().toInstant();
                type = typeOf(path, attributes);
                if (decision == ScanDecision.PROTECTED_EXCLUDE) {
                    emit(new ScannedEntry(path, type, null, modifiedAt, Instant.now(), protection,
                            ScanStatus.SUCCESS, CoverageStatus.PROTECTED_EXCLUDED, 1, null, null));
                } else if (type == ScanEntryType.DIRECTORY) {
                    stack.push(open(path, parent, protection, decision, attempt));
                } else {
                    // 링크가 가리키는 데이터는 이 디렉토리의 용량이 아니므로 0으로 본다.
                    long size = type == ScanEntryType.LINK ? 0 : attributes.size();
                    emit(new ScannedEntry(path, type, size, modifiedAt, Instant.now(), protection,
                            ScanStatus.SUCCESS, CoverageStatus.COMPLETE, 0, null,
                            fingerprints.file(String.valueOf(path.getFileName()), type, size, modifiedAt)));
                }
            } catch (IOException e) {
                emitFailure(path, type, modifiedAt, protection, e);
            }
        }

        private void finish(OpenDirectory directory) {
            stack.pop();
            directory.close();
            ScanIssue issue = null;
            try {
                if (directory.listingFailure != null) {
                    throw directory.listingFailure;
                }
                // 목록을 읽는 동안 디렉토리가 링크로 바뀌었다면 다른 위치의 항목이 섞였을 수 있다.
                requireNotReplaced(directory.path);
            } catch (IOException e) {
                issue = issueOf(directory.path, e);
            }
            if (canRetry(directory, issue)) {
                retries++;
                directory.children.clear();
                listener.onDiscard(directory.path);
                visit(directory.path, directory.decision.stricter(policy.inspect(directory.path)), directory.attempt + 1);
                return;
            }
            if (issue == ScanIssue.REPLACED || issue == ScanIssue.NOT_FOUND) {
                // 하위 항목이 링크 너머에서 읽은 정보일 수 있으므로 용량에도 반영하지 않는다.
                listener.onDiscard(directory.path);
                directory.forgetChildren();
            }
            if (issue != null) {
                if (directory.protection == ProtectionStatus.PROTECTED) {
                    directory.excludedCount++;
                } else {
                    directory.missing = true;
                }
            }
            CoverageStatus coverage = directory.missing ? CoverageStatus.UNEXPECTED_MISSING
                    : directory.excludedCount > 0 ? CoverageStatus.PROTECTED_EXCLUDED : CoverageStatus.COMPLETE;
            // 확인한 용량이 하나도 없는 불완전한 디렉토리는 0이 아니라 미확인이다.
            Long size = coverage == CoverageStatus.COMPLETE || directory.sizeObserved ? directory.size : null;
            Fingerprint fingerprint = directory.missing || issue != null ? null
                    : fingerprints.directory(directory.children);
            directory.children.clear();
            emit(new ScannedEntry(directory.path, ScanEntryType.DIRECTORY, size, directory.modifiedAt, Instant.now(),
                    directory.protection, directory.missing ? ScanStatus.PARTIAL_SUCCESS : ScanStatus.SUCCESS,
                    coverage, directory.excludedCount, issue, fingerprint, directory.protectedBytes,
                    directory.containsGuarded), directory.counts);
        }

        private boolean canRetry(OpenDirectory directory, ScanIssue issue) {
            return (issue == null ? directory.retryable : issue == ScanIssue.IO_ERROR)
                    && !cancelled && directory.protection != ProtectionStatus.PROTECTED
                    && directory.attempt < limits.retriesPerDirectory() && retries < limits.retriesPerScan()
                    && directory.counts.entries <= limits.retryEntryLimit();
        }

        private void emitFailure(Path path, ScanEntryType type, Instant modifiedAt, ProtectionStatus protection,
                IOException failure) {
            // 보호 대상의 조회 실패는 예상된 제외이고, 일반 대상의 조회 실패는 예상 밖 누락이다.
            // 탐색 도중 사라진 항목도 이름 변경이나 교체일 수 있으므로 조회 실패로 처리한다.
            boolean expected = protection == ProtectionStatus.PROTECTED;
            emit(new ScannedEntry(path, type, null, modifiedAt, Instant.now(), protection,
                    expected ? ScanStatus.SUCCESS : ScanStatus.FAILED,
                    expected ? CoverageStatus.PROTECTED_EXCLUDED : CoverageStatus.UNEXPECTED_MISSING,
                    expected ? 1 : 0, issueOf(path, failure), null));
        }

        private void emitOutOfScope(Path path) {
            emit(new ScannedEntry(path, ScanEntryType.UNKNOWN, null, null, Instant.now(), ProtectionStatus.UNKNOWN,
                    ScanStatus.NOT_SCANNED, CoverageStatus.UNOBSERVED, 0, ScanIssue.OUT_OF_SCOPE, null));
        }

        /** 디렉토리를 열고 여는 사이 링크로 바뀌지 않았는지 확인한다. */
        private OpenDirectory open(Path path, OpenDirectory parent, ProtectionStatus protection,
                ScanDecision decision, int attempt) throws IOException {
            DirectoryStream<Path> stream = Files.newDirectoryStream(path);
            try {
                // 부모의 상위 디렉토리들은 목록이 열려 있는 동안 Windows가 이름 변경을 막으므로 다시 확인하지 않는다.
                BasicFileAttributes attributes = requireNotReplaced(path);
                if (parent != null) {
                    requireNotReplaced(parent.path);
                }
                return new OpenDirectory(path, attributes.lastModifiedTime().toInstant(), protection, stream,
                        fingerprints.new Children(), decision, attempt);
            } catch (IOException e) {
                stream.close();
                throw e;
            }
        }

        /** 항목을 전달하고 상위 디렉토리에 합산한다. */
        private void emit(ScannedEntry entry) {
            emit(entry, new Counts());
        }

        /** @param counts 항목의 전체 하위 개수. 항목 자신을 더해 상위로 전달한다 */
        private void emit(ScannedEntry entry, Counts counts) {
            last = entry;
            counts.add(entry);
            total = counts;
            OpenDirectory parent = stack.peek();
            if (parent != null) {
                parent.add(entry, counts);
            }
            listener.onEntry(entry);
        }
    }

    /** 디렉토리의 전체 하위 항목 수. 다시 조회하면 중복되지 않도록 디렉토리별로 센다. */
    private static final class Counts {

        private long entries;
        private long files;
        private long directories;
        private long failures;

        void add(ScannedEntry entry) {
            entries++;
            if (entry.issue() != null && entry.issue() != ScanIssue.OUT_OF_SCOPE && !entry.isAbsenceConfirmed()) {
                failures++;
            }
            if (entry.issue() != ScanIssue.NOT_FOUND) {
                if (entry.type() == ScanEntryType.FILE) {
                    files++;
                } else if (entry.type() == ScanEntryType.DIRECTORY) {
                    directories++;
                }
            }
        }

        void add(Counts other) {
            entries += other.entries;
            files += other.files;
            directories += other.directories;
            failures += other.failures;
        }
    }

    /** 탐색 중인 디렉토리와 지금까지의 합계 */
    private static final class OpenDirectory {

        private final Path path;
        private final Instant modifiedAt;
        private final ProtectionStatus protection;
        private final DirectoryStream<Path> stream;
        private final Iterator<Path> paths;
        private final FingerprintBuilder.Children children;
        private final ScanDecision decision;
        private final int attempt;
        private Counts counts = new Counts();
        private boolean retryable;

        private long size;
        private boolean sizeObserved;
        private boolean missing;
        private int excludedCount;
        private long protectedBytes;
        private boolean containsGuarded;
        private IOException listingFailure;

        OpenDirectory(Path path, Instant modifiedAt, ProtectionStatus protection, DirectoryStream<Path> stream,
                FingerprintBuilder.Children children, ScanDecision decision, int attempt) {
            this.path = path;
            this.modifiedAt = modifiedAt;
            this.protection = protection;
            this.stream = stream;
            this.paths = stream.iterator();
            this.children = children;
            this.decision = decision;
            this.attempt = attempt;
        }

        void add(ScannedEntry child, Counts childCounts) {
            counts.add(childCounts);
            retryable |= child.issue() == ScanIssue.NOT_FOUND || child.issue() == ScanIssue.IO_ERROR;
            if (child.sizeBytes() != null) {
                size += child.sizeBytes();
                sizeObserved = true;
            }
            missing |= child.coverageStatus() == CoverageStatus.UNEXPECTED_MISSING
                    || child.coverageStatus() == CoverageStatus.UNOBSERVED;
            excludedCount += child.excludedProtectedCount();
            protectedBytes += child.protectedBytes();
            containsGuarded |= child.containsGuarded() || child.protectionStatus() != ProtectionStatus.GENERAL;
            if (missing) {
                children.clear();
            } else {
                children.add(child);
            }
        }

        void forgetChildren() {
            size = 0;
            sizeObserved = false;
            excludedCount = 0;
            protectedBytes = 0;
            containsGuarded = false;
            counts = new Counts();
        }

        void close() {
            try {
                stream.close();
            } catch (IOException e) {
                // 목록 조회용 핸들이므로 닫지 못해도 이미 수집한 결과에는 영향이 없다.
            }
        }
    }

    /**
     * Windows는 이름 끝의 점과 공백을 떼고 경로를 해석한다. 이런 항목을 그대로 조회하면 없는 파일로 오인하거나
     * 이름이 비슷한 다른 파일을 읽게 되므로 조회 실패로 처리한다.
     */
    private static void requireAddressable(Path path) throws IOException {
        String name = String.valueOf(path.getFileName());
        if (File.separatorChar == '\\' && (name.endsWith(".") || name.endsWith(" "))) {
            throw new UnsupportedNameException();
        }
    }

    private static BasicFileAttributes readAttributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static ScanEntryType typeOf(Path path, BasicFileAttributes attributes) throws IOException {
        if (isLink(path, attributes)) {
            return ScanEntryType.LINK;
        }
        return attributes.isDirectory() ? ScanEntryType.DIRECTORY : ScanEntryType.FILE;
    }

    /**
     * 다른 위치를 가리키는 항목인지 확인한다.
     *
     * <p>Windows 접합점은 isSymbolicLink()가 false이고 isOther()만 true이다. OneDrive 폴더처럼 링크가 아닌 항목도
     * isOther()일 수 있으므로 실제 경로가 달라지는지로 구분한다.
     */
    private static boolean isLink(Path path, BasicFileAttributes attributes) throws IOException {
        if (attributes.isSymbolicLink()) {
            return true;
        }
        if (!attributes.isOther()) {
            return false;
        }
        try {
            return !path.toRealPath().equals(path);
        } catch (NoSuchFileException e) {
            // 가리키는 대상이 없는 링크
            return true;
        } catch (IOException e) {
            if (attributes.isDirectory()) {
                throw e;
            }
            return true;
        }
    }

    private static BasicFileAttributes requireNotReplaced(Path directory) throws IOException {
        BasicFileAttributes attributes = readAttributes(directory);
        if (!attributes.isDirectory() || isLink(directory, attributes)) {
            throw new ReplacedException();
        }
        return attributes;
    }

    private static ScanIssue issueOf(Path path, IOException failure) {
        if (failure instanceof AccessDeniedException) {
            return ScanIssue.ACCESS_DENIED;
        }
        if (failure instanceof ReplacedException) {
            return ScanIssue.REPLACED;
        }
        if (failure instanceof UnsupportedNameException) {
            return ScanIssue.UNSUPPORTED_NAME;
        }
        return failure instanceof NoSuchFileException && isAbsent(path) ? ScanIssue.NOT_FOUND : ScanIssue.IO_ERROR;
    }

    /**
     * 경로가 실제로 없는지 확인한다. 가장 가까운 상위 경로에 접근할 수 있어야 부재로 인정하므로,
     * 드라이브 분리나 대상이 없는 링크는 부재로 보지 않는다.
     */
    private static boolean isAbsent(Path path) {
        for (Path current = path; current != null; current = current.getParent()) {
            try {
                readAttributes(current);
            } catch (NoSuchFileException e) {
                continue;
            } catch (IOException e) {
                return false;
            }
            return !current.equals(path) && Files.exists(current);
        }
        return false;
    }

    /** 존재하는 가장 가까운 상위 디렉토리가 링크를 거치지 않는 실제 경로인지 확인한다. */
    private static boolean isReachedWithoutLink(Path path) {
        for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
            try {
                return parent.toRealPath().equals(parent);
            } catch (NoSuchFileException e) {
                if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        return false;
    }

    /** 디렉토리가 링크나 다른 유형으로 바뀜 */
    private static final class ReplacedException extends IOException {
    }

    /** Windows에서 일반 경로로 조회할 수 없는 이름 */
    private static final class UnsupportedNameException extends IOException {
    }
}
