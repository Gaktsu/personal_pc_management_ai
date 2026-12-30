package com.aiagent.core.model;

/** 관찰 범위. 확정 메타데이터에는 COMPLETE와 PROTECTED_EXCLUDED만 저장할 수 있다. */
public enum CoverageStatus {
    COMPLETE, PROTECTED_EXCLUDED, UNEXPECTED_MISSING, UNOBSERVED
}
