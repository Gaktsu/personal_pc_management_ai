package com.aiagent.core.model;

/**
 * 설치 목록과 비교할 프로그램: 확정 프로그램과, 현재 요청에서 이미 관찰한 임시 프로그램
 *
 * @param registrations 등록 위치. 모르면 null
 * @param installationStatus 확정 설치 상태. 확정 설치 정보가 없으면 null이며 version과 installLocation도 null이다
 */
public record KnownProgram(
        long programId,
        String registrations,
        String version,
        String installLocation,
        InstallationStatus installationStatus) {
}
