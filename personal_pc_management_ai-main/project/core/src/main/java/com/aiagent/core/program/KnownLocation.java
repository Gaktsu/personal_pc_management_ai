package com.aiagent.core.program;

/** 프로그램 데이터가 저장되는 사전 정의 위치. 에이전트는 실제 경로 대신 이 이름과 그 아래의 상대 경로만 제안할 수 있다. */
public enum KnownLocation {
    PROGRAM_FILES, PROGRAM_FILES_X86, PROGRAM_DATA, LOCAL_APP_DATA, LOCAL_LOW_APP_DATA, ROAMING_APP_DATA
}
