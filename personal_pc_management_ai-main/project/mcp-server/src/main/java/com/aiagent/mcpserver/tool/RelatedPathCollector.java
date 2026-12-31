package com.aiagent.mcpserver.tool;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.BatchStage;
import com.aiagent.core.model.BudgetScope;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.CoverageStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.RequestBudget;
import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.RequestTarget;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TargetType;
import com.aiagent.core.program.ProgramLocations;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.RequestTargetRepository;
import com.aiagent.core.repository.TargetRepository;
import com.aiagent.core.scan.FileScanner;
import com.aiagent.core.scan.PathProbe;
import com.aiagent.core.scan.SafetyScanPolicy;
import com.aiagent.core.scan.ScanDecision;
import com.aiagent.core.scan.ScanEntryType;
import com.aiagent.core.scan.ScanIssue;
import com.aiagent.core.scan.ScanListener;
import com.aiagent.core.scan.ScanSummary;
import com.aiagent.core.scan.ScannedEntry;
import com.aiagent.core.scan.VolumeIdentity;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.repository.BudgetUsageRepository.Scope;
import com.aiagent.mcpserver.tool.TargetAccess.Allowed;

import org.springframework.stereotype.Component;

/**
 * 관련 경로 하나를 고정 정책으로 검사하고 요청의 허용 목록에 추가한다.
 *
 * <p>이미 수집한 경로는 다시 탐색하지 않는다. 초기 범위 밖의 경로는 위치 규칙과 시스템 보호 규칙을 모두 통과하고 링크를 거치지
 * 않을 때만 승인하며, 승인한 디렉토리의 전체 하위 용량을 조회해 기록한다.
 */
@Component
class RelatedPathCollector {

    /** 승인한 경로 하나에서 대상으로 등록할 최대 디렉토리 수. 얕은 디렉토리부터 등록하며 용량은 전체를 합산한다 */
    static final int MAX_DIRECTORIES = 2000;
    /** 끝까지 조회하지 못한 확장 대상의 표시. 이 이유가 있는 대상만 다시 조회한다 */
    static final String SCAN_STOPPED = "실행 시간 제한으로 일부만 조회했습니다.";

    /**
     * @param reused 이미 수집한 정보를 사용했으면 true
     * @param omittedChildren 하위 디렉토리 중 등록하지 않은 것이 있으면 true
     */
    record Collected(Allowed allowed, boolean reused, boolean omittedChildren) {
    }

    private final TargetAccess access;
    private final TargetRepository targets;
    private final RequestTargetRepository requestTargets;
    private final ObservationRepository observations;
    private final ConfirmedDataRepository confirmed;
    private final BudgetUsageRepository budgets;
    private final ProgramLocations locations;
    private final FileScanner scanner = new FileScanner();

    RelatedPathCollector(TargetAccess access, TargetRepository targets, RequestTargetRepository requestTargets,
            ObservationRepository observations, ConfirmedDataRepository confirmed, BudgetUsageRepository budgets,
            ProgramLocations locations) {
        this.access = access;
        this.targets = targets;
        this.requestTargets = requestTargets;
        this.observations = observations;
        this.confirmed = confirmed;
        this.budgets = budgets;
        this.locations = locations;
    }

    /**
     * 경로를 확인하고, 필요하면 승인해 수집한다.
     *
     * @param path 위치 규칙으로 만든 절대 경로. 에이전트가 전달한 문자열을 그대로 사용하면 안 된다
     * @param finish 근거 기록과 배정. 수집 기록과 같은 트랜잭션에서 실행하므로, 중간에 멈춰도 분석이 필요한 대상이 배정되지 않은
     *        PENDING으로 남지 않는다
     * @throws ToolException 허용할 수 없거나, 없거나, 조회하지 못한 경로인 경우
     */
    <T> T collect(ToolCall call, Path path, Function<Collected, T> finish) {
        call.check();
        Path real = requireDirectory(path);
        AnalysisRequest request = call.request();
        Optional<Target> known = findKnown(request.id(), real);
        if (known.isPresent()) {
            Allowed allowed = access.require(request, known.get().id());
            boolean initial = allowed.scope().scopeType() == RequestScope.INITIAL;
            // 초기 수집 결과를 다시 조회하면 상위 디렉토리의 관찰값과 어긋나므로 그대로 사용한다.
            // 승인한 확장 경로는 시간 제한으로 멈췄을 때만 다시 조회한다. 접근 거부는 반복해도 해결되지 않는다.
            if (initial || !SCAN_STOPPED.equals(allowed.scope().failureReason())) {
                return call.write(() -> finish.apply(new Collected(allowed, true, false)));
            }
        } else if (SafetyScanPolicy.forStoredRoot(Path.of(request.rootPath())).inspect(real) != ScanDecision.OUT_OF_SCOPE) {
            throw new ToolException(ToolErrorCode.PATH_CHANGED, "초기 범위 안에 있지만 초기 수집에서 확인하지 못한 경로입니다.");
        }
        if (call.batch().stage() == BatchStage.GROUPING) {
            throw new ToolException(ToolErrorCode.STAGE_NOT_ALLOWED, "그룹화 단계에서는 분석 범위를 확대할 수 없습니다.");
        }
        call.write(() -> {
            // 다시 조회하는 비용도 같으므로 새 경로와 똑같이 센다. 탐색에 실패해도 되돌리지 않는다.
            budgets.consume(request.id(), RequestBudget.EXPANSION, 1,
                    List.of(new Scope(BudgetScope.REQUEST, Long.toString(request.id()))));
            return null;
        });
        return scan(call, real, finish);
    }

    /** 위치 규칙과 보호 규칙을 검사하고, 링크를 거치지 않는 실제 디렉토리인지 확인한다. */
    private Path requireDirectory(Path path) {
        SafetyScanPolicy policy = SafetyScanPolicy.forStoredRoot(path);
        requirePolicy(path, policy);
        PathProbe probe = scanner.probe(path, policy);
        if (probe.issue() == ScanIssue.NOT_FOUND) {
            throw new ToolException(ToolErrorCode.NOT_FOUND, "존재하지 않는 경로입니다.");
        }
        if (probe.issue() == ScanIssue.REPLACED || probe.issue() == null && probe.type() == ScanEntryType.LINK) {
            throw new ToolException(ToolErrorCode.OUT_OF_SCOPE, "다른 위치를 가리키는 링크는 따라가지 않습니다.");
        }
        if (probe.issue() != null) {
            throw new ToolException(ToolErrorCode.ACCESS_FAILED, "경로를 조회하지 못했습니다. 없다는 뜻이 아닙니다.");
        }
        if (probe.type() != ScanEntryType.DIRECTORY || !probe.path().equals(path)) {
            throw new ToolException(ToolErrorCode.OUT_OF_SCOPE, "디렉토리의 실제 이름이 아닙니다.");
        }
        return probe.path();
    }

    private void requirePolicy(Path path, SafetyScanPolicy policy) {
        ProtectionStatus protection = policy.inspect(path).protectionStatus();
        // 범위를 넓힐 때는 보호 여부를 판별하지 못한 경로도 허용하지 않는다.
        if (protection != ProtectionStatus.GENERAL) {
            throw new ToolException(ToolErrorCode.PROTECTED, protection == ProtectionStatus.PROTECTED
                    ? "시스템 보호 대상이므로 조회할 수 없습니다." : "시스템 관련 여부를 확인할 수 없어 범위를 확장하지 않습니다.");
        }
        if (!locations.isAcceptable(path)) {
            throw new ToolException(ToolErrorCode.OUT_OF_SCOPE, "프로그램 하나의 경로로 보기에 너무 넓거나 허용되지 않는 위치입니다.");
        }
    }

    private Optional<Target> findKnown(long requestId, Path path) {
        return targets.findProvisionalByPath(requestId, path.toString())
                .or(() -> targets.findConfirmedByPath(path.toString()))
                .filter(target -> target.type() == TargetType.DIRECTORY)
                .filter(target -> requestTargets.find(requestId, target.id()).isPresent());
    }

    private <T> T scan(ToolCall call, Path root, Function<Collected, T> finish) {
        Directories found = new Directories();
        String volumeId = VolumeIdentity.of(root);
        ScanSummary summary = scanner.scan(root, SafetyScanPolicy.forStoredRoot(root), call::shouldStop, found);
        ScannedEntry entry = summary.root();
        if (entry.type() != ScanEntryType.DIRECTORY || entry.issue() != null) {
            call.check();
            throw new ToolException(ToolErrorCode.ACCESS_FAILED, "경로를 조회하지 못했습니다. 없다는 뜻이 아닙니다.");
        }
        String sameVolume = volumeId != null && volumeId.equals(VolumeIdentity.of(root)) ? volumeId : null;
        // 시간 제한으로 멈췄으면 확인한 부분까지 불완전한 용량으로 기록한다. 취소되었으면 기록이 거부된다.
        return call.write(() -> {
            Collected collected = record(call.request(), root, found.entries.values(), sameVolume);
            RequestTarget state = collected.allowed().scope();
            requestTargets.updateAnalysisStatus(state.requestId(), state.targetId(), state.analysisStatus(),
                    summary.cancelled() ? SCAN_STOPPED : null);
            // 배정할 때 멈춘 이유를 덮어쓰지 않도록 바뀐 상태를 다시 읽는다.
            return finish.apply(new Collected(access.require(call.request(), state.targetId()), collected.reused(),
                    collected.omittedChildren()));
        });
    }

    private Collected record(AnalysisRequest request, Path root, Iterable<ScannedEntry> found, String volumeId) {
        long requestId = request.id();
        Map<String, Target> registered = new HashMap<>();
        targets.findExpansionTree(requestId, root.toString()).forEach(t -> registered.put(t.absolutePath(), t));
        List<ScannedEntry> entries = new ArrayList<>();
        found.forEach(entries::add);
        entries.sort(Comparator.comparingInt((ScannedEntry e) -> e.path().getNameCount())
                .thenComparing(e -> e.path().toString()));

        Map<String, Long> ids = new HashMap<>();
        Set<String> seen = new HashSet<>();
        boolean omitted = false;
        for (ScannedEntry entry : entries) {
            String path = entry.path().toString();
            seen.add(path);
            if (ids.size() >= MAX_DIRECTORIES && !registered.containsKey(path)) {
                omitted = true;
                continue;
            }
            Long id = register(requestId, entry.path(), ids);
            ids.put(path, id);
            // 초기 범위의 대상이 이 경로 안에 있으면 초기 수집 결과를 유지한다.
            if (requestTargets.find(requestId, id).map(RequestTarget::scopeType).orElseThrow() == RequestScope.APPROVED_EXPANSION) {
                observations.saveTarget(entry.toObservation(requestId, id,
                        confirmed.findTargetMetadata(requestId, id).orElse(null), volumeId));
            }
        }
        registered.values().stream().filter(target -> !seen.contains(target.absolutePath()))
                .forEach(target -> markIfDeleted(requestId, target, volumeId));
        return new Collected(access.require(request, ids.get(root.toString())), false, omitted);
    }

    private long register(long requestId, Path path, Map<String, Long> ids) {
        Target target = findKnown(requestId, path).orElse(null);
        if (target != null) {
            return target.id();
        }
        long id = targets.findConfirmedByPath(path.toString()).filter(t -> t.type() == TargetType.DIRECTORY)
                .map(Target::id).orElseGet(() -> {
                    Long parent = ids.get(path.getParent().toString());
                    if (parent == null) {
                        parent = findKnown(requestId, path.getParent()).map(Target::id).orElse(null);
                    }
                    return targets.insertProvisional(requestId, parent, path.getFileName().toString(),
                            TargetType.DIRECTORY, path.toString());
                });
        requestTargets.add(requestId, id, RequestScope.APPROVED_EXPANSION);
        return id;
    }

    /** 이전 조회에서 등록했지만 다시 조회할 때 없어진 하위 디렉토리가 최신 정보로 확정되지 않게 한다. */
    private void markIfDeleted(long requestId, Target target, String volumeId) {
        Path path = Path.of(target.absolutePath());
        if (scanner.probe(path, SafetyScanPolicy.forStoredRoot(path)).issue() == ScanIssue.NOT_FOUND) {
            observations.saveTarget(new TargetObservation(requestId, target.id(), null, ProtectionStatus.GENERAL,
                    Instant.now(), CoverageStatus.COMPLETE, 0, null, null, null, null, ScanStatus.SUCCESS,
                    ChangeStatus.DELETED_CONFIRMED, 0, false, volumeId));
        }
    }

    /** 탐색한 디렉토리만 모은다. 초기 수집과 같이 개별 파일은 저장하지 않고, 보호 대상은 허용 목록에 넣지 않는다. */
    private static final class Directories implements ScanListener {

        private final Map<String, ScannedEntry> entries = new HashMap<>();

        @Override
        public void onEntry(ScannedEntry entry) {
            if (entry.type() == ScanEntryType.DIRECTORY && entry.protectionStatus() != ProtectionStatus.PROTECTED) {
                entries.put(entry.path().toString(), entry);
            }
        }

        @Override
        public void onDiscard(Path directory) {
            // 대소문자를 구분하는 디렉토리도 있으므로 Path가 아니라 문자열로 비교한다.
            entries.keySet().removeIf(path -> path.startsWith(directory + "\\"));
        }
    }
}
