package com.aiagent.mcpserver.tool;

import java.util.List;

import com.aiagent.core.model.AnalysisBatch;
import com.aiagent.core.model.BatchStage;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.RegistrationStatus;
import com.aiagent.core.model.RequestBudget;
import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.ResultValidity;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.TargetAnalysisStatus;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.RequestTargetRepository;
import com.aiagent.mcpserver.repository.BatchAssignmentRepository;
import com.aiagent.mcpserver.repository.BudgetUsageRepository;
import com.aiagent.mcpserver.tool.TargetAccess.Allowed;

import org.springframework.stereotype.Component;

/**
 * 초기 범위 밖에서 승인된 대상을 현재 묶음에서 분석할지 정한다. 에이전트는 배정을 요청하거나 묶음을 고를 수 없다.
 *
 * <p>분석이 필요하지만 지금 배정할 수 없으면 NOT_ANALYZED로 남긴다. application은 이 대상을 다음 묶음에 배정할 수 있고,
 * 끝까지 분석하지 못하면 요청은 일부 완료가 된다.
 */
@Component
class ExpansionAssigner {

    /** 묶음 하나에 추가할 수 있는 대상 수. 추가 대상 때문에 원래 대상의 분석이 밀리지 않게 한다 */
    static final int MAX_PER_BATCH = 5;

    /** 대상의 배정 상태 */
    public enum Assignment {
        /** 현재 묶음의 대상. 이 세션에서 판단을 제출할 수 있다 */
        CURRENT_BATCH,
        /** 다른 묶음에 배정된 대상 */
        OTHER_BATCH,
        /** 분석이 필요하지만 이 세션에서는 할 수 없는 대상 */
        FOLLOW_UP,
        /** 용량이 작거나, 이전 판단이 유효하거나, 상위 대상에 포함되어 따로 분석하지 않는 대상 */
        NOT_REQUIRED
    }

    private final BatchAssignmentRepository assignments;
    private final BudgetUsageRepository budgets;
    private final RequestTargetRepository requestTargets;
    private final ConfirmedDataRepository confirmed;

    ExpansionAssigner(BatchAssignmentRepository assignments, BudgetUsageRepository budgets,
            RequestTargetRepository requestTargets, ConfirmedDataRepository confirmed) {
        this.assignments = assignments;
        this.budgets = budgets;
        this.requestTargets = requestTargets;
        this.confirmed = confirmed;
    }

    /** 관련 경로로 확인한 대상을 배정한다. {@link ToolCall#write} 안에서 호출해야 한다. */
    Assignment assign(ToolCall call, Allowed allowed) {
        long requestId = call.request().id();
        long targetId = allowed.target().id();
        List<Long> batches = assignments.findBatchIds(requestId, targetId);
        if (!batches.isEmpty()) {
            return batches.contains(call.batch().id()) ? Assignment.CURRENT_BATCH : Assignment.OTHER_BATCH;
        }
        if (allowed.scope().scopeType() == RequestScope.INITIAL) {
            // 초기 대상은 application이 이미 선별했으므로 그 결정을 바꾸지 않는다.
            return allowed.scope().analysisStatus() == TargetAnalysisStatus.NOT_ANALYZED
                    ? Assignment.FOLLOW_UP : Assignment.NOT_REQUIRED;
        }
        TargetObservation o = allowed.observation();
        boolean observed = isObserved(allowed);
        if (observed && !needsAnalysis(call, allowed)) {
            return Assignment.NOT_REQUIRED;
        }
        String reason = !observed ? "대상이나 하위 항목의 일부를 조회하지 못했습니다."
                : o.containsGuarded() ? "보호 대상이 포함되어 하위 항목을 나누어 분석해야 합니다."
                : unassignableReason(requestId, call.batch());
        if (reason == null) {
            assignments.assign(requestId, call.batch().id(), targetId);
            requestTargets.updateAnalysisStatus(requestId, targetId, TargetAnalysisStatus.PENDING, null);
            return Assignment.CURRENT_BATCH;
        }
        // 시간 제한으로 멈췄다는 이유는 다시 조회할 대상을 찾는 데 사용하므로 유지한다.
        requestTargets.updateAnalysisStatus(requestId, targetId, TargetAnalysisStatus.NOT_ANALYZED,
                RelatedPathCollector.SCAN_STOPPED.equals(allowed.scope().failureReason())
                        ? RelatedPathCollector.SCAN_STOPPED : reason);
        return Assignment.FOLLOW_UP;
    }

    /** 이번 판단을 확정할 수 있을 만큼 관찰했는지 확인한다. 초기 대상의 선별 기준과 같다. */
    private static boolean isObserved(Allowed allowed) {
        TargetObservation o = allowed.observation();
        return o != null && o.scanStatus() == ScanStatus.SUCCESS && o.metadataHash() != null && o.volumeId() != null
                && (allowed.target().registrationStatus() == RegistrationStatus.PROVISIONAL
                        || o.volumeId().equals(allowed.target().volumeId()));
    }

    private boolean needsAnalysis(ToolCall call, Allowed allowed) {
        TargetObservation o = allowed.observation();
        long requestId = call.request().id();
        boolean previousValid = o.changeStatus() == ChangeStatus.UNCHANGED
                && confirmed.findResult(requestId, allowed.target().id())
                        .filter(r -> r.validityStatus() == ResultValidity.VALID).isPresent();
        return o.candidateBytes() >= call.request().minSizeBytes() && !previousValid
                && !assignments.isAncestorAssigned(requestId, allowed.target().absolutePath());
    }

    /** 배정할 수 없는 이유를 구한다. 기존 대상의 제출에 필요한 한도를 먼저 남긴다. 배정할 수 있으면 null이다. */
    private String unassignableReason(long requestId, AnalysisBatch batch) {
        if (batch.stage() != BatchStage.BATCH_ANALYSIS) {
            return "묶음 분석 단계가 아니므로 분석 대상을 추가하지 않았습니다.";
        }
        if (assignments.countExpansions(requestId, batch.id()) >= MAX_PER_BATCH) {
            return "현재 묶음에 추가할 수 있는 대상 수를 넘었습니다.";
        }
        // 묶음의 남은 한도는 이 묶음의 대상이, 요청과 단계의 남은 한도는 대기 중인 묶음의 대상까지 함께 사용한다.
        if (budgets.remainingCalls(requestId, RequestBudget.QUERY, batch) < 1
                || budgets.remainingInBatch(requestId, RequestBudget.SUBMIT, batch)
                        <= assignments.countUnfinished(requestId, batch.id())
                || budgets.remainingInStage(requestId, RequestBudget.SUBMIT, batch)
                        <= assignments.countUnfinished(requestId, null)) {
            return "남은 호출 한도가 부족해 현재 묶음에 추가하지 못했습니다.";
        }
        return null;
    }
}
