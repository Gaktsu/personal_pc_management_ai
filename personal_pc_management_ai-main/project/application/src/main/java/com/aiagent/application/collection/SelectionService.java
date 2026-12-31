package com.aiagent.application.collection;

import java.util.List;
import java.util.Map;

import com.aiagent.application.finalization.PreviousJudgementReviewer;
import com.aiagent.application.repository.AnalysisBatchRepository;
import com.aiagent.application.repository.FinalizationQueryRepository;
import com.aiagent.application.repository.RequestControlRepository;
import com.aiagent.application.repository.RequestSnapshot;
import com.aiagent.core.model.BatchStage;
import com.aiagent.core.model.CollectionStatus;
import com.aiagent.core.model.RequestStatus;
import com.aiagent.core.model.TargetAnalysisStatus;
import com.aiagent.core.repository.RequestAccessException;
import com.aiagent.core.repository.RequestTargetRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 탐색이 끝난 요청에서 분석할 대상을 고르고 묶음에 배정한다. 확정 데이터는 읽기만 한다.
 *
 * <p>설치 프로그램 정보를 근거로 하는 판단은 이번 요청의 설치 관찰값이 있어야 재사용할 수 있으므로,
 * 설치 목록을 조회한다면 이 단계보다 먼저 저장해야 한다.
 */
@Service
public class SelectionService {

    private final RequestControlRepository control;
    private final FinalizationQueryRepository query;
    private final PreviousJudgementReviewer reviewer;
    private final RequestTargetRepository requestTargets;
    private final AnalysisBatchRepository batches;

    public SelectionService(RequestControlRepository control, FinalizationQueryRepository query,
            PreviousJudgementReviewer reviewer, RequestTargetRepository requestTargets,
            AnalysisBatchRepository batches) {
        this.control = control;
        this.query = query;
        this.reviewer = reviewer;
        this.requestTargets = requestTargets;
        this.batches = batches;
    }

    /**
     * 분석 대상을 선별해 용량이 큰 순서로 묶음에 배정하고 요청을 분석 단계로 바꾼다.
     *
     * @param requestId 분석 요청 ID
     * @param targetsPerBatch 묶음 하나에 배정할 최대 대상 수
     * @return 선별 결과. 취소 요청된 요청이면 아무것도 바꾸지 않는다
     * @throws RequestAccessException 없거나 종료되었거나 이미 선별을 마친 요청이거나, 초기 탐색을 끝까지 마치지 않은 요청인 경우
     */
    @Transactional
    public SelectionResult select(long requestId, int targetsPerBatch) {
        if (targetsPerBatch < 1) {
            throw new IllegalArgumentException("묶음에는 대상을 하나 이상 배정해야 합니다.");
        }
        if (!control.lock(requestId)) {
            throw new RequestAccessException("없거나 이미 정리된 요청입니다: " + requestId);
        }
        RequestSnapshot snapshot = query.load(requestId);
        if (snapshot.request().status() != RequestStatus.COLLECTING) {
            throw new RequestAccessException("탐색 중인 요청이 아닙니다: " + requestId);
        }
        if (snapshot.request().cancelRequestedAt() != null) {
            return new SelectionResult(true, List.of(), Map.of());
        }
        if (snapshot.request().collectionStatus() != CollectionStatus.COMPLETED) {
            throw new RequestAccessException("초기 탐색을 마치지 않은 요청입니다: " + requestId);
        }
        SelectionResult result = new TargetSelector(snapshot, reviewer.review(snapshot)).select();
        // 정상적으로 제외한 대상은 PENDING으로 두고, 분석이 필요하지만 할 수 없는 대상만 미분석으로 표시한다.
        result.decisions().forEach((targetId, decision) -> {
            if (decision.outcome() == TargetSelection.Outcome.NOT_ANALYZED) {
                requestTargets.updateAnalysisStatus(requestId, targetId, TargetAnalysisStatus.NOT_ANALYZED,
                        decision == TargetSelection.VOLUME_UNVERIFIED ? "이전에 확인한 저장 장치와 같은지 확인하지 못했습니다."
                                : "대상이나 하위 항목의 일부를 조회하지 못했습니다.");
            }
        });
        List<Long> selected = result.selected();
        for (int from = 0, order = 0; from < selected.size(); from += targetsPerBatch, order++) {
            batches.create(requestId, BatchStage.BATCH_ANALYSIS, order,
                    selected.subList(from, Math.min(from + targetsPerBatch, selected.size())));
        }
        control.updateStatus(requestId, RequestStatus.ANALYZING);
        return result;
    }
}
