package com.aiagent.core.scan;

/**
 * 완전하게 관찰한 항목의 메타데이터 지문(SHA-256, 소문자 16진수). 파일 내용은 반영하지 않는다.
 *
 * @param metadataHash 전체 하위 항목의 상대 경로·유형·크기·수정 시각. 파일이면 자신의 이름·유형·크기·수정 시각
 * @param directMetadataHash 직속 파일의 이름·유형·크기·수정 시각과 직속 디렉토리의 이름·유형. 파일이면 metadataHash와 같다
 * @param coverageHash 관찰 범위. 관찰하지 못한 보호 대상의 상대 경로와 이유. 전부 관찰했으면 어떤 항목이든 같은 값이다
 */
public record Fingerprint(String metadataHash, String directMetadataHash, String coverageHash) {
}
