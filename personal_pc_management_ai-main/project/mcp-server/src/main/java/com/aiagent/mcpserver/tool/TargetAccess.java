package com.aiagent.mcpserver.tool;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;

import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.RequestTarget;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.RequestTargetRepository;
import com.aiagent.core.repository.TargetRepository;
import com.aiagent.core.scan.FileScanner;
import com.aiagent.core.scan.PathProbe;
import com.aiagent.core.scan.SafetyScanPolicy;
import com.aiagent.core.scan.ScanDecision;
import com.aiagent.core.scan.ScanIssue;

import org.springframework.stereotype.Component;

/**
 * 대상 ID를 실제 경로로 바꾸고 접근해도 되는지 검사한다. ID가 있다는 사실만으로는 허용하지 않는다.
 *
 * <p>요청의 허용 목록을 확인한 뒤, 저장된 분류를 믿지 않고 실제 경로에 범위와 시스템 보호 규칙을 다시 적용한다.
 */
@Component
class TargetAccess {

    /**
     * 접근이 허용된 대상
     *
     * @param observation 이번 요청의 관찰값. 없으면 null
     * @param policy 이 대상의 경로에 적용한 정책
     */
    record Allowed(Target target, RequestTarget scope, TargetObservation observation, ProtectionStatus protection,
            SafetyScanPolicy policy) {
    }

    private final TargetRepository targets;
    private final RequestTargetRepository requestTargets;
    private final ObservationRepository observations;
    private final FileScanner scanner = new FileScanner();

    TargetAccess(TargetRepository targets, RequestTargetRepository requestTargets, ObservationRepository observations) {
        this.targets = targets;
        this.requestTargets = requestTargets;
        this.observations = observations;
    }

    /** @throws ToolException 허용되지 않았거나, 범위를 벗어났거나, 시스템 보호 대상인 경우 */
    Allowed require(AnalysisRequest request, long targetId) {
        Target target = targets.findInRequest(request.id(), targetId)
                .orElseThrow(() -> new ToolException(ToolErrorCode.NOT_ALLOWED, "이번 요청에 허용되지 않은 대상입니다."));
        RequestTarget scope = requestTargets.find(request.id(), targetId).orElseThrow();
        TargetObservation observation = observations.findTarget(request.id(), targetId).orElse(null);
        // 초기 대상은 요청의 시작 경로 안에 있어야 한다. 승인된 확장 대상은 승인된 그 경로만 허용한다.
        String root = scope.scopeType() == RequestScope.INITIAL ? request.rootPath() : target.absolutePath();
        SafetyScanPolicy policy;
        ScanDecision decision;
        try {
            policy = SafetyScanPolicy.forStoredRoot(Path.of(root));
            decision = policy.inspect(Path.of(target.absolutePath()));
        } catch (InvalidPathException e) {
            throw new ToolException(ToolErrorCode.OUT_OF_SCOPE, "분석 범위 안인지 확인할 수 없는 대상입니다.");
        }
        if (decision == ScanDecision.OUT_OF_SCOPE) {
            throw new ToolException(ToolErrorCode.OUT_OF_SCOPE, "이번 요청의 분석 범위를 벗어난 대상입니다.");
        }
        if (decision.protectionStatus() == ProtectionStatus.PROTECTED
                || observation != null && observation.protectionStatus() == ProtectionStatus.PROTECTED) {
            throw new ToolException(ToolErrorCode.PROTECTED, "시스템 보호 대상이므로 조회할 수 없습니다.");
        }
        return new Allowed(target, scope, observation, decision.protectionStatus(), policy);
    }

    /** 다른 정보에 포함된 대상을 보여 줘도 되는지 확인할 때 사용한다. */
    Optional<Allowed> find(AnalysisRequest request, long targetId) {
        try {
            return Optional.of(require(request, targetId));
        } catch (ToolException e) {
            return Optional.empty();
        }
    }

    /**
     * 수집한 뒤 경로가 사라지거나 링크로 바뀌지 않았는지 실제 파일 시스템에서 확인한다. 파일 내용은 읽지 않는다.
     * 접근 거부처럼 바뀌었다고 단정할 수 없는 실패는 통과시키며, 이때는 수집한 값을 그대로 제공한다.
     *
     * @throws ToolException 경로가 바뀐 경우
     */
    void requireUnchanged(Allowed allowed) {
        PathProbe probe = scanner.probe(Path.of(allowed.target().absolutePath()), allowed.policy());
        boolean typeChanged = probe.issue() == null && !probe.type().name().equals(allowed.target().type().name());
        if (typeChanged || probe.issue() == ScanIssue.NOT_FOUND || probe.issue() == ScanIssue.REPLACED
                || probe.issue() == ScanIssue.OUT_OF_SCOPE) {
            throw new ToolException(ToolErrorCode.PATH_CHANGED, "수집한 뒤 사라졌거나 다른 항목으로 바뀐 대상입니다.");
        }
    }
}
