package com.aiagent.core.model;

/** 식별자 등록 상태. RETIRING은 target의 확정 트랜잭션 내부에서만 사용한다. */
public enum RegistrationStatus {
    PROVISIONAL, CONFIRMED, RETIRING
}
