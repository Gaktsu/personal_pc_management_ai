package com.aiagent.core.program;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aiagent.core.model.ProgramRegistration;
import com.aiagent.core.model.ProgramSource;
import com.aiagent.core.model.ScanStatus;

/**
 * 설치 목록 조회 결과. 목록에 등록하지 않는 프로그램(포터블 앱 등)은 포함되지 않는다.
 *
 * @param entries 이름이 있는 설치 항목. 출처 순서이며 중복을 합치기 전이다
 * @param unresolved 키는 있지만 프로그램으로 읽지 못한 항목(읽기 실패, 이름 없음, 다른 프로그램의 구성 요소)
 * @param sources 출처별 조회 결과
 */
public record InstalledProgramScan(List<Entry> entries, Set<ProgramRegistration> unresolved,
        Map<ProgramSource, SourceStatus> sources, Instant collectedAt) {

    /** installLocation은 내부 전용이며 외부로 제공할 때는 마스킹해야 한다. 확인할 수 없는 버전과 위치는 null이다. */
    public record Entry(ProgramRegistration registration, String name, String version, String installLocation) {
    }

    /** @param failureCode 실패 원인 코드. 실패가 없으면 null */
    public record SourceStatus(ScanStatus status, String failureCode, int programCount) {
    }

    /** 이 위치에 등록된 프로그램이 지금도 있는지 알 수 없으면 true. 목록에 없다는 것과 구분한다. */
    boolean isUnverifiable(ProgramRegistration registration) {
        return sources.get(registration.source()).status() == ScanStatus.FAILED || unresolved.contains(registration);
    }
}
