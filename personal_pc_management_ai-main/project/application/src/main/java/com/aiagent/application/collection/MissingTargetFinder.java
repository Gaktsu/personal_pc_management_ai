package com.aiagent.application.collection;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

import com.aiagent.application.repository.ScanRecordRepository;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TargetType;
import com.aiagent.core.scan.FileScanner;
import com.aiagent.core.scan.PathProbe;
import com.aiagent.core.scan.ScanEntryType;
import com.aiagent.core.scan.ScanIssue;
import com.aiagent.core.scan.ScanPolicy;

import org.springframework.stereotype.Component;

/**
 * 이전에 확정했지만 이번 탐색에서 발견하지 못한 대상이 삭제된 것인지 확인하지 못한 것인지 구분한다.
 *
 * <p>삭제로 보려면 가까운 상위 디렉토리의 존재를 이번 탐색에서 확인했고, 경로를 다시 직접 조회해도 없거나 다른 유형이며,
 * 대상을 확정했을 때와 같은 장치가 연결되어 있어야 한다.
 */
@Component
class MissingTargetFinder {

    private final ScanRecordRepository records;

    MissingTargetFinder(ScanRecordRepository records) {
        this.records = records;
    }

    /**
     * 발견하지 못한 확정 대상의 관찰값을 만든다. 파일 시스템을 조회하므로 트랜잭션 밖에서 호출해야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param root 탐색 시작 경로
     * @param rootIssue 시작 경로 자체를 조회하지 못한 이유. 조회했으면 null
     * @param scanner 경로 재확인에 사용할 탐색기
     * @param policy 탐색에 사용한 정책
     * @param volumeId 탐색한 장치의 식별값. 확인하지 못했으면 null이며 아무 대상도 삭제로 보지 않는다
     * @param cancelled 취소가 요청되었으면 true. 대상마다 확인하며, 취소되면 찾은 데까지만 반환하므로 저장하면 안 된다
     * @return 저장할 관찰값. 삭제된 디렉토리의 하위 대상과 조회하지 않은 보호 대상의 하위 대상은 포함하지 않는다
     */
    List<TargetObservation> find(long requestId, String root, ScanIssue rootIssue, FileScanner scanner,
            ScanPolicy policy, String volumeId, BooleanSupplier cancelled) {
        List<TargetObservation> found = new ArrayList<>();
        // 대소문자를 구분하는 디렉토리에서는 이름의 대소문자만 다른 항목이 따로 존재하므로 경로를 문자열로 구분한다.
        Set<String> onOtherVolume = withParents(records.findUnobservedOnOtherVolume(requestId, root, volumeId));
        Set<String> deleted = new HashSet<>();
        Map<String, Optional<TargetObservation>> observed = new HashMap<>();
        for (Target target : records.findUnobservedConfirmed(requestId, root)) {
            if (cancelled.getAsBoolean()) {
                return found;
            }
            Path path = Path.of(target.absolutePath());
            // 삭제된 디렉토리의 저장된 하위 대상은 확정 단계에서 함께 처리한다.
            if (isUnderAny(path, deleted)) {
                continue;
            }
            ProtectionStatus protection = policy.inspect(path).protectionStatus();
            TargetObservation ancestor = nearestObserved(requestId, path, observed);
            if (ancestor == null || ancestor.scanStatus() == ScanStatus.FAILED) {
                // 시작 경로가 없다는 사실만으로는 삭제인지, 드라이브나 폴더 구성이 바뀐 것인지 알 수 없다.
                boolean tried = target.absolutePath().equals(root) && rootIssue != ScanIssue.OUT_OF_SCOPE;
                found.add(unknown(requestId, target, protection, tried));
                continue;
            }
            PathProbe probe = scanner.probe(path, policy);
            // 같은 드라이브 문자에 다른 장치가 연결되었을 수 있으므로, 이 장치에서 확정한 대상만 삭제로 본다.
            if (isGone(target, probe) && !onOtherVolume.contains(target.absolutePath())) {
                deleted.add(target.absolutePath());
                found.add(deleted(requestId, target, protection));
            } else if (protection != ProtectionStatus.PROTECTED
                    && ancestor.protectionStatus() != ProtectionStatus.PROTECTED) {
                // 보호 대상 내부를 조회하지 못한 것은 예상된 제외이므로 누락으로 기록하지 않는다.
                found.add(unknown(requestId, target, protection, true));
            }
        }
        if (rootIssue == null) {
            findRenamedRoots(requestId, root, scanner, policy, volumeId, cancelled, found);
        }
        return found;
    }

    /**
     * 시작 경로나 그 상위의 이름이 대소문자만 바뀌었으면 이전 이름으로 확정한 대상은 더 이상 존재하지 않는다.
     * 대소문자를 구분하는 디렉토리에서는 다른 디렉토리일 수 있으므로, 이전 경로의 실제 경로가 시작 경로일 때만 처리한다.
     */
    private void findRenamedRoots(long requestId, String root, FileScanner scanner, ScanPolicy policy, String volumeId,
            BooleanSupplier cancelled, List<TargetObservation> found) {
        for (String oldRoot : records.findOtherSpellings(root)) {
            PathProbe probe = scanner.probe(Path.of(oldRoot), policy);
            if (probe.issue() != null || !probe.path().toString().equals(root)) {
                continue;
            }
            Set<String> onOtherVolume = withParents(records.findUnobservedOnOtherVolume(requestId, oldRoot, volumeId));
            Set<String> deleted = new HashSet<>();
            for (Target target : records.findUnobservedConfirmed(requestId, oldRoot)) {
                if (cancelled.getAsBoolean()) {
                    return;
                }
                if (isUnderAny(Path.of(target.absolutePath()), deleted)) {
                    continue;
                }
                ProtectionStatus protection = policy.inspect(Path.of(target.absolutePath())).protectionStatus();
                if (onOtherVolume.contains(target.absolutePath())) {
                    found.add(unknown(requestId, target, protection, true));
                } else {
                    deleted.add(target.absolutePath());
                    found.add(deleted(requestId, target, protection));
                }
            }
        }
    }

    private TargetObservation nearestObserved(long requestId, Path path,
            Map<String, Optional<TargetObservation>> cache) {
        for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
            Optional<TargetObservation> observation = cache.computeIfAbsent(parent.toString(),
                    key -> records.findObservation(requestId, key));
            if (observation.isPresent()) {
                return observation.get();
            }
        }
        return null;
    }

    /** 경로가 없거나, 다른 유형 또는 대소문자가 다른 이름으로 바뀌었으면 저장된 대상은 더 이상 존재하지 않는다. */
    private static boolean isGone(Target target, PathProbe probe) {
        if (probe.issue() != null) {
            return probe.issue() == ScanIssue.NOT_FOUND;
        }
        ScanEntryType expected = target.type() == TargetType.FILE ? ScanEntryType.FILE : ScanEntryType.DIRECTORY;
        return probe.type() != expected || !probe.path().toString().equals(target.absolutePath());
    }

    /** 디렉토리를 삭제로 확정하면 저장된 하위 대상도 제거되므로, 하위에 다른 장치의 대상이 있는 디렉토리도 포함한다. */
    private static Set<String> withParents(List<String> paths) {
        Set<String> all = new HashSet<>();
        for (String path : paths) {
            for (Path p = Path.of(path); p != null && all.add(p.toString()); p = p.getParent()) {
            }
        }
        return all;
    }

    private static boolean isUnderAny(Path path, Set<String> directories) {
        for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
            if (directories.contains(parent.toString())) {
                return true;
            }
        }
        return false;
    }

    /** @param tried 조회를 시도했으나 확인하지 못했으면 true, 상위를 조회하지 못해 시도하지 않았으면 false */
    private static TargetObservation unknown(long requestId, Target target, ProtectionStatus protection, boolean tried) {
        return new TargetObservation(requestId, target.id(), null, protection, tried ? Instant.now() : null,
                tried ? CoverageStatus.UNEXPECTED_MISSING : CoverageStatus.UNOBSERVED, 0, null, null, null, null,
                tried ? ScanStatus.FAILED : ScanStatus.NOT_SCANNED, ChangeStatus.UNKNOWN, 0, false, null);
    }

    private static TargetObservation deleted(long requestId, Target target, ProtectionStatus protection) {
        return new TargetObservation(requestId, target.id(), null, protection, Instant.now(), CoverageStatus.COMPLETE, 0,
                null, null, null, null, ScanStatus.SUCCESS, ChangeStatus.DELETED_CONFIRMED, 0, false, null);
    }
}
