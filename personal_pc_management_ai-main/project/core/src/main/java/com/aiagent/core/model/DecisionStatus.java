package com.aiagent.core.model;

/** 정리 판단: 후보 / 비후보 / 판단 보류 / 프로그램 제거로만 정리 가능 */
public enum DecisionStatus {
    CANDIDATE, NOT_CANDIDATE, ON_HOLD, PROGRAM_REMOVAL_ONLY
}
