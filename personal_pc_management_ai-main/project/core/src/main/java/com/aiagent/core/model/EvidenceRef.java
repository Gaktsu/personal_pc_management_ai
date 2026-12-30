package com.aiagent.core.model;

/** 임시 제출이 참조하는 근거. 확정 근거와 임시 근거는 ID 체계가 다르므로 정확히 하나만 가진다. */
public record EvidenceRef(
        Long evidenceId,
        Long tempEvidenceId) {

    public EvidenceRef {
        if ((evidenceId == null) == (tempEvidenceId == null)) {
            throw new IllegalArgumentException("확정 근거와 임시 근거 중 정확히 하나만 지정해야 합니다.");
        }
    }

    /**
     * 확정 근거를 가리키는 참조를 만든다.
     *
     * @param evidenceId 확정 근거 ID
     * @return 확정 근거 참조
     */
    public static EvidenceRef confirmed(long evidenceId) {
        return new EvidenceRef(evidenceId, null);
    }

    /**
     * 현재 요청의 임시 근거를 가리키는 참조를 만든다.
     *
     * @param tempEvidenceId 임시 근거 ID
     * @return 임시 근거 참조
     */
    public static EvidenceRef temporary(long tempEvidenceId) {
        return new EvidenceRef(null, tempEvidenceId);
    }
}
