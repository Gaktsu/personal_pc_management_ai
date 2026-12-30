package com.aiagent.application.finalization;

import java.time.Instant;
import java.util.List;

import com.aiagent.core.model.DecisionStatus;
import com.aiagent.core.model.EvidenceType;
import com.aiagent.core.model.ResultValidity;
import com.aiagent.core.model.TargetAnalysisStatus;
import com.aiagent.core.model.TargetType;

/**
 * 종료 화면에 표시할 결과. DB에 저장하지 않으며 임시 데이터를 정리하기 전에 만든다.
 *
 * @param message               종료 원인이나 저장 실패 안내. 없으면 null
 * @param temporaryDataCleaned  임시 데이터 정리까지 끝났으면 true
 * @param candidateBytes        정리 후보의 예상 확보 용량 합계
 * @param programRemovalBytes   프로그램 제거로만 정리 가능한 용량 합계
 */
public record RequestResultView(
        long requestId,
        Completion completion,
        Storage storage,
        boolean temporaryDataCleaned,
        String message,
        Instant endedAt,
        Grouping grouping,
        List<TargetView> targets,
        List<GroupView> groups,
        ByteTotal candidateBytes,
        ByteTotal programRemovalBytes) {

    /** 정상 완료 / 일부 완료 / 사용자 중단 / 전체 분석 불가 오류 */
    public enum Completion {
        COMPLETED, PARTIALLY_COMPLETED, CANCELLED, FAILED
    }

    /** 확정 저장 결과: 저장됨 / 저장 실패로 이전 값 유지 / 저장 대상 아님 */
    public enum Storage {
        SAVED, SAVE_FAILED, NOT_APPLIED
    }

    /** 그룹화 상태. NOT_REQUIRED는 이번에 분석한 대상이 없어 그룹화가 필요 없는 경우이다. */
    public enum Grouping {
        COMPLETED, INCOMPLETE, NOT_REQUIRED
    }

    /**
     * 용량 합계.
     *
     * @param knownBytes 확인된 용량의 합
     * @param incomplete 용량을 확정할 수 없는 대상이 있어 실제 합계와 다를 수 있으면 true
     */
    public record ByteTotal(long knownBytes, boolean incomplete) {
    }

    /**
     * 대상별 결과.
     *
     * @param path             실제 경로. 화면 전용이며 외부로 전달할 때는 마스킹해야 한다
     * @param sizeBytes        확인한 용량. 미확인이면 null
     * @param sizePartial      일부만 합산한 용량이면 true
     * @param deleted          실제 삭제가 확정되었으면 true. 하위 대상이 존재해 삭제 관찰이 모순되면 false
     * @param scanIncomplete   탐색하지 않았거나 탐색 실패·누락·모순의 영향을 받았으면 true
     * @param outsideScope     초기 지정 범위 밖에서 발견했으면 true
     * @param current          이번 판단. 없으면 null
     * @param previous         이전 확정 판단. 이번 판단으로 대체해 저장했거나 없으면 null
     * @param notSavedReason   이번 판단을 확정하지 않은 이유. 검증을 통과했거나 판단이 없으면 null.
     *                         실제 저장 여부는 {@link RequestResultView#storage()}로 확인한다
     */
    public record TargetView(long targetId, String path, TargetType type, Long sizeBytes, boolean sizePartial,
            boolean protectedTarget, boolean deleted, boolean scanIncomplete, boolean outsideScope, TargetAnalysisStatus analysisStatus,
            JudgementView current, JudgementView previous, ExclusionReason notSavedReason) {
    }

    /**
     * 판단 내용.
     *
     * @param validity         이전 확정 판단의 유효성. 이번 판단이면 null
     * @param reclaimableBytes 예상 확보 용량. 해당하지 않거나 불확실하면 null
     */
    public record JudgementView(DecisionStatus decision, String purpose, String confirmedFacts, String inference,
            String analysisScope, Instant analyzedAt, ResultValidity validity, Long reclaimableBytes,
            List<EvidenceView> evidence) {
    }

    public record EvidenceView(EvidenceType type, String source, String content) {
    }

    /** @param confirmed 확정 그룹에 반영되는 그룹이면 true. 그룹화 미완료로 표시만 하면 false */
    public record GroupView(long programId, String programName, List<Long> targetIds, boolean confirmed) {
    }

    /**
     * 저장 처리가 끝난 뒤의 상태를 반영한 새 결과를 만든다.
     *
     * @param newStorage 확정 저장 결과
     * @param cleaned    임시 데이터 정리까지 끝났으면 true
     * @param newMessage 안내 문구. 없으면 null
     * @return 상태만 바뀐 결과
     */
    RequestResultView withStorage(Storage newStorage, boolean cleaned, String newMessage) {
        return new RequestResultView(requestId, completion, newStorage, cleaned, newMessage, endedAt, grouping, targets,
                groups, candidateBytes, programRemovalBytes);
    }
}
