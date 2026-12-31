package com.aiagent.application.finalization;

import java.time.Instant;
import java.util.Set;

import com.aiagent.application.repository.FinalizationQueryRepository;
import com.aiagent.application.repository.RequestSnapshot;
import com.aiagent.core.repository.TargetRepository;

import org.springframework.stereotype.Service;

/**
 * 분석을 시작하기 전에 기존 확정 판단을 재사용할 수 있는지 확인한다.
 * 확정할 때와 같은 규칙을 사용하므로, 여기서 재사용한 판단이 확정 단계에서 다른 이유로 재검토되지 않는다.
 */
@Service
public class PreviousJudgementReviewer {

    private final FinalizationQueryRepository query;
    private final TargetRepository targets;

    public PreviousJudgementReviewer(FinalizationQueryRepository query, TargetRepository targets) {
        this.query = query;
        this.targets = targets;
    }

    /**
     * 검토 결과.
     *
     * @param reusable 지문이 마지막 검토 때와 같고, 근거가 모두 유효하며, 관련 근거나 그룹의 변경에 영향받지 않은 대상 ID
     * @param volumeUnverified 확정할 때와 같은 저장 장치인지 확인하지 못해 결과를 확정할 수 없는 대상 ID
     */
    public record Review(Set<Long> reusable, Set<Long> volumeUnverified) {
    }

    /**
     * 기존 판단을 재사용할 수 있는 대상과 확정할 수 없는 대상을 찾는다. DB를 읽기만 한다.
     *
     * @param snapshot 탐색 결과가 기록된 요청
     * @return 검토 결과
     */
    public Review review(RequestSnapshot snapshot) {
        return new FinalizationPlanner(query, targets, snapshot, FinalizationInput.NONE, Instant.now()).review();
    }
}
