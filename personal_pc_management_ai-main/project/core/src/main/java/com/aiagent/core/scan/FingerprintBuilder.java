package com.aiagent.core.scan;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import com.aiagent.core.model.CoverageStatus;

/**
 * 메타데이터 지문을 만든다.
 *
 * <p>항목을 32바이트 지문으로 줄여 모은 뒤 정렬해서 합치므로 탐색 순서의 영향을 받지 않는다. 하위 디렉토리는 완성된 지문
 * 하나로만 남으므로 메모리에는 탐색 중인 디렉토리들의 직속 항목 수만큼만 유지된다.
 *
 * <p>기록 형식을 바꾸면 저장된 지문과 비교할 수 없으므로 FORMAT도 함께 바꿔야 한다.
 */
final class FingerprintBuilder {

    private static final String FORMAT = "v1";

    private final MessageDigest sha256;
    private final DataOutputStream out;
    private final String fullCoverage;
    private final int entryLimit;
    private int heldEntries;

    /** @param entryLimit 동시에 보관할 최대 항목 수. 넘으면 해당 디렉토리와 그 상위의 지문을 만들지 않는다 */
    FingerprintBuilder(int entryLimit) {
        this.entryLimit = entryLimit;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), sha256));
        fullCoverage = combine("coverage", List.of());
    }

    /** 파일이나 링크의 지문 */
    Fingerprint file(String name, ScanEntryType type, long size, Instant modifiedAt) {
        String hash = HexFormat.of().formatHex(digest("file", () -> {
            out.writeUTF(type.name());
            out.writeUTF(name);
            writeState(size, modifiedAt);
        }));
        return new Fingerprint(hash, hash, fullCoverage);
    }

    /** 디렉토리의 지문. 보관 한도를 넘었으면 null이다 */
    Fingerprint directory(Children children) {
        if (children.overflow) {
            return null;
        }
        return new Fingerprint(combine("tree", children.all), combine("direct", children.direct),
                combine("coverage", children.unobserved));
    }

    private void addChild(Children children, ScannedEntry child) {
        String name = child.path().getFileName().toString();
        Fingerprint fingerprint = child.fingerprint();
        if (fingerprint != null && child.type() != ScanEntryType.DIRECTORY) {
            byte[] file = HexFormat.of().parseHex(fingerprint.metadataHash());
            children.direct.add(file);
            children.all.add(file);
            return;
        }
        // 디렉토리이거나 관찰하지 못한 보호 대상이다.
        byte[] nameAndType = digest("name", () -> {
            out.writeUTF(child.type().name());
            out.writeUTF(name);
        });
        children.direct.add(nameAndType);
        if (fingerprint == null) {
            children.all.add(nameAndType);
            children.unobserved.add(digest("unobserved", () -> {
                out.writeUTF(name);
                out.writeUTF(child.issue() == null ? "EXCLUDED" : child.issue().name());
            }));
            return;
        }
        children.all.add(digest("directory", () -> {
            out.writeUTF(name);
            writeState(child.sizeBytes(), child.modifiedAt());
            out.writeUTF(fingerprint.metadataHash());
        }));
        if (!fingerprint.coverageHash().equals(fullCoverage)) {
            children.unobserved.add(digest("partial", () -> {
                out.writeUTF(name);
                out.writeUTF(fingerprint.coverageHash());
            }));
        }
    }

    private void writeState(Long size, Instant modifiedAt) throws IOException {
        // 미확인 용량(null)과 0을 구분한다.
        out.writeBoolean(size != null);
        out.writeLong(size == null ? 0 : size);
        out.writeLong(modifiedAt.getEpochSecond());
        out.writeInt(modifiedAt.getNano());
    }

    private String combine(String kind, List<byte[]> digests) {
        byte[][] sorted = digests.toArray(byte[][]::new);
        Arrays.sort(sorted, Arrays::compareUnsigned);
        return HexFormat.of().formatHex(digest(kind, () -> {
            out.writeInt(sorted.length);
            for (byte[] digest : sorted) {
                out.write(digest);
            }
        }));
    }

    private byte[] digest(String kind, Content content) {
        try {
            out.writeUTF(FORMAT);
            out.writeUTF(kind);
            content.write();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return sha256.digest();
    }

    private interface Content {
        void write() throws IOException;
    }

    /** 디렉토리 하나의 직속 항목 지문 */
    final class Children {

        private final List<byte[]> direct = new ArrayList<>();
        private final List<byte[]> all = new ArrayList<>();
        private final List<byte[]> unobserved = new ArrayList<>();
        private boolean overflow;

        void add(ScannedEntry child) {
            // 완전히 조회했는데 지문이 없는 하위 디렉토리는 보관 한도를 넘은 것이므로 상위의 지문도 만들 수 없다.
            overflow |= heldEntries >= entryLimit
                    || child.fingerprint() == null && child.coverageStatus() == CoverageStatus.COMPLETE;
            if (overflow) {
                clear();
                return;
            }
            addChild(this, child);
            heldEntries++;
        }

        /** 보관한 항목을 비운다. */
        void clear() {
            heldEntries -= all.size();
            direct.clear();
            all.clear();
            unobserved.clear();
        }
    }
}
