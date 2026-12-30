package com.aiagent.core.model;

/** 이전 확정값과 비교한 변경 상태 */
public enum ChangeStatus {
    NEW_OBSERVATION, CHANGED, UNCHANGED, DELETED_CONFIRMED, UNKNOWN
}
