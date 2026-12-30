package com.aiagent.core.model;

/** 요청을 종료한 처리. 완료 분류가 아니라, 경합하는 종료 처리 중 어느 것이 유효한지 구분하는 값이다. */
public enum EndType {
    COMPLETE, CANCEL, FAIL
}
