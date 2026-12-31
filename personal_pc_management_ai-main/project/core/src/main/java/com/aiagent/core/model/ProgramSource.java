package com.aiagent.core.model;

/**
 * 설치 목록을 읽는 레지스트리 영역. 같은 프로그램이 여러 곳에 있으면 먼저 선언한 출처의 값을 사용한다.
 *
 * <p>HKLM의 32비트와 64비트 영역은 분리되어 있다. HKCU는 두 영역이 같은 키를 공유하지만, 일부 설치 프로그램이
 * HKCU의 Wow6432Node 아래에 직접 기록하므로 따로 읽는다.
 */
public enum ProgramSource {
    HKLM_64, HKLM_32, HKCU, HKCU_WOW64
}
