package com.aiagent.application.collection;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import com.aiagent.application.repository.ScanRecordRepository;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetMetadata;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TargetType;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.RequestTargetRepository;
import com.aiagent.core.repository.TargetRepository;
import com.aiagent.core.scan.Fingerprint;
import com.aiagent.core.scan.ScanEntryType;
import com.aiagent.core.scan.ScanIssue;
import com.aiagent.core.scan.ScanListener;
import com.aiagent.core.scan.ScannedEntry;

import org.springframework.stereotype.Component;

/**
 * 탐색 결과를 요청의 임시 저장소에 기록한다.
 *
 * <p>디렉토리는 모두 기록하고, 파일은 이미 확정되어 있는 것만 기록한다 (설계 Q6). 링크, 유형을 모르는 새 항목,
 * 범위 밖 항목은 기록하지 않으므로 에이전트에 제공되지 않는다.
 */
@Component
class ScanRecorder {

    private static final int BATCH_SIZE = 500;

    private final TargetRepository targets;
    private final RequestTargetRepository requestTargets;
    private final ObservationRepository observations;
    private final ConfirmedDataRepository confirmed;
    private final ScanRecordRepository records;

    ScanRecorder(TargetRepository targets, RequestTargetRepository requestTargets, ObservationRepository observations,
            ConfirmedDataRepository confirmed, ScanRecordRepository records) {
        this.targets = targets;
        this.requestTargets = requestTargets;
        this.observations = observations;
        this.confirmed = confirmed;
        this.records = records;
    }

    /**
     * 요청 하나의 기록을 시작한다.
     *
     * @param requestId 분석 요청 ID
     * @param root 탐색 시작 경로
     * @param write 전달받은 작업을 짧은 쓰기 트랜잭션에서 실행한다
     */
    Session start(long requestId, String root, Consumer<Runnable> write) {
        return new Session(requestId, root, write);
    }

    /** 이미 요청에 있는 대상이면 허용 정보를 유지하고 관찰값만 바꾼다. */
    void save(TargetObservation observation) {
        if (requestTargets.find(observation.requestId(), observation.targetId()).isEmpty()) {
            requestTargets.add(observation.requestId(), observation.targetId(), RequestScope.INITIAL);
        }
        observations.saveTarget(observation);
    }

    /** 이전 확정값과 비교한다. 비교할 수 없으면 변경되었다고도, 그대로라고도 하지 않는다. */
    static ChangeStatus compare(TargetMetadata before, ScannedEntry now) {
        if (now.scanStatus() != ScanStatus.SUCCESS) {
            return ChangeStatus.UNKNOWN;
        }
        if (before == null) {
            return ChangeStatus.NEW_OBSERVATION;
        }
        Fingerprint fingerprint = now.fingerprint();
        // 관찰 범위가 다르면 지문이 달라도 실제 변경인지 알 수 없다.
        if (fingerprint == null || before.metadataHash() == null
                || !fingerprint.coverageHash().equals(before.coverageHash())) {
            return ChangeStatus.UNKNOWN;
        }
        return fingerprint.metadataHash().equals(before.metadataHash())
                && Objects.equals(fingerprint.directMetadataHash(), before.directMetadataHash())
                ? ChangeStatus.UNCHANGED : ChangeStatus.CHANGED;
    }

    /** 요청 하나의 기록 상태. 항목을 모아 여러 번의 짧은 트랜잭션으로 저장한다. */
    final class Session implements ScanListener {

        private final long requestId;
        private final String root;
        private final Consumer<Runnable> write;
        private final Set<String> confirmedFiles;
        private final List<Runnable> pending = new ArrayList<>();
        /** 부모가 아직 기록되지 않은 임시 대상. 탐색 중인 디렉토리들의 직속 항목만 남는다. */
        private final Map<String, List<Long>> waitingForParent = new HashMap<>();

        private Session(long requestId, String root, Consumer<Runnable> write) {
            this.requestId = requestId;
            this.root = root;
            this.write = write;
            this.confirmedFiles = new HashSet<>(records.findConfirmedFilePaths(root));
        }

        @Override
        public void onEntry(ScannedEntry entry) {
            String path = entry.path().toString();
            boolean known = entry.type() == ScanEntryType.DIRECTORY
                    || entry.type() == ScanEntryType.FILE && (confirmedFiles.contains(path) || path.equals(root))
                    || entry.type() == ScanEntryType.UNKNOWN && entry.scanStatus() != ScanStatus.NOT_SCANNED;
            // 시작 경로의 부재는 삭제로 확정할 수 없으므로 여기서 기록하지 않고 누락 대상 확인 단계에서 처리한다.
            if (known && !entry.isAbsenceConfirmed()) {
                add(() -> record(entry, path));
            }
        }

        @Override
        public void onDiscard(Path directory) {
            String path = directory.toString();
            add(() -> {
                records.discardBelow(requestId, path);
                // 대소문자를 구분하는 디렉토리도 있으므로 Path가 아니라 문자열로 비교한다.
                String prefix = path.endsWith("\\") ? path : path + "\\";
                waitingForParent.keySet().removeIf(parent -> parent.equals(path) || parent.startsWith(prefix));
            });
        }

        void flush() {
            if (!pending.isEmpty()) {
                write.accept(() -> pending.forEach(Runnable::run));
                pending.clear();
            }
        }

        private void add(Runnable action) {
            pending.add(action);
            if (pending.size() >= BATCH_SIZE) {
                flush();
            }
        }

        private void record(ScannedEntry entry, String path) {
            Optional<Target> existing = targets.findConfirmedByPath(path);
            TargetType type = switch (entry.type()) {
                case FILE -> TargetType.FILE;
                case DIRECTORY -> TargetType.DIRECTORY;
                case LINK, UNKNOWN -> null;
            };
            if (type != null) {
                existing = existing.filter(target -> target.type() == type);
            }
            // 유형을 모르거나 사라진 항목은 이미 확정된 대상일 때만 기록한다.
            if (existing.isEmpty() && (type == null || entry.issue() == ScanIssue.NOT_FOUND)) {
                return;
            }
            long id = existing.map(Target::id).orElseGet(() -> register(path, type));
            if (type == TargetType.DIRECTORY) {
                records.linkParent(requestId, id, waitingForParent.getOrDefault(path, List.of()));
                waitingForParent.remove(path);
            }
            Fingerprint f = entry.fingerprint();
            // 확정 메타데이터는 요청에 허용된 대상만 조회할 수 있으므로 허용 목록에 먼저 추가한다.
            if (requestTargets.find(requestId, id).isEmpty()) {
                requestTargets.add(requestId, id, RequestScope.INITIAL);
            }
            TargetMetadata before = confirmed.findTargetMetadata(requestId, id).orElse(null);
            save(new TargetObservation(requestId, id, entry.modifiedAt(), entry.protectionStatus(), entry.collectedAt(),
                    entry.coverageStatus(), entry.excludedProtectedCount(), f == null ? null : f.coverageHash(),
                    f == null ? null : f.metadataHash(), entry.sizeBytes(), f == null ? null : f.directMetadataHash(),
                    entry.scanStatus(), compare(before, entry), entry.protectedBytes(), entry.containsGuarded(), null));
        }

        private long register(String path, TargetType type) {
            Path file = Path.of(path);
            String name = file.getFileName() == null ? path : file.getFileName().toString();
            long id = targets.insertProvisional(requestId, null, name, type, path);
            if (!path.equals(root)) {
                waitingForParent.computeIfAbsent(file.getParent().toString(), key -> new ArrayList<>()).add(id);
            }
            return id;
        }
    }
}
