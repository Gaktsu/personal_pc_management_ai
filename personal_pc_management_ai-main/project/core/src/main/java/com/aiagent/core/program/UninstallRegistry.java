package com.aiagent.core.program;

import java.util.List;

import com.aiagent.core.model.ProgramSource;

/** 설치 목록 레지스트리를 읽는 통로. 정해진 출처만 읽을 수 있고, 임의의 경로 조회나 쓰기 기능은 제공하지 않는다. */
public interface UninstallRegistry {

    /**
     * 설치 항목 하나의 원래 값. 값이 없으면 null이다.
     *
     * @param parentKeyName 다른 프로그램의 업데이트나 구성 요소이면 그 프로그램의 키 이름
     */
    record Entry(String displayName, String displayVersion, String installLocation, String parentKeyName) {
    }

    /**
     * 출처에 등록된 모든 항목의 키 이름을 읽는다.
     *
     * @throws RegistryReadException 목록을 끝까지 읽지 못한 경우
     */
    List<String> keyNames(ProgramSource source) throws RegistryReadException;

    /**
     * 항목 하나를 읽는다.
     *
     * @throws RegistryReadException 항목을 읽지 못한 경우. 값이 없는 것은 실패가 아니다
     */
    Entry read(ProgramSource source, String keyName) throws RegistryReadException;
}
