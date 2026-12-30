package com.aiagent.core.model;

/** 요청 진행 상태. ENDED 이후에는 다른 상태로 바뀌지 않는다. */
public enum RequestStatus {
    COLLECTING, ANALYZING, GROUPING, REANALYZING, ENDED
}
