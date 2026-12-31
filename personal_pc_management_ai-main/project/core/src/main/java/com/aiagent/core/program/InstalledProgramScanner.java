package com.aiagent.core.program;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aiagent.core.model.ProgramRegistration;
import com.aiagent.core.model.ProgramSource;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.program.InstalledProgramScan.Entry;
import com.aiagent.core.program.InstalledProgramScan.SourceStatus;

import org.springframework.stereotype.Component;

/** 모든 출처의 설치 목록을 읽는다. 한 출처나 항목을 읽지 못해도 나머지를 계속 읽고 실패를 결과에 남긴다. */
@Component
public class InstalledProgramScanner {

    private final UninstallRegistry registry;

    public InstalledProgramScanner(UninstallRegistry registry) {
        this.registry = registry;
    }

    /** 설치 목록을 조회한다. DB를 사용하지 않으므로 트랜잭션 밖에서 호출해야 한다. */
    public InstalledProgramScan scan() {
        Instant collectedAt = Instant.now();
        List<Entry> entries = new ArrayList<>();
        Set<ProgramRegistration> unresolved = new HashSet<>();
        Map<ProgramSource, SourceStatus> sources = new EnumMap<>(ProgramSource.class);
        for (ProgramSource source : ProgramSource.values()) {
            sources.put(source, scan(source, entries, unresolved));
        }
        return new InstalledProgramScan(entries, unresolved, sources, collectedAt);
    }

    private SourceStatus scan(ProgramSource source, List<Entry> entries, Set<ProgramRegistration> unresolved) {
        List<String> keyNames;
        try {
            keyNames = registry.keyNames(source);
        } catch (RegistryReadException e) {
            // 사용자별 목록은 그 사용자가 설치한 프로그램이 없으면 키 자체가 없다. 시스템 목록은 항상 있어야 한다.
            boolean emptyUserList = e.code().equals(RegistryReadException.NOT_FOUND)
                    && (source == ProgramSource.HKCU || source == ProgramSource.HKCU_WOW64);
            return emptyUserList ? new SourceStatus(ScanStatus.SUCCESS, null, 0)
                    : new SourceStatus(ScanStatus.FAILED, e.code(), 0);
        }
        int count = 0;
        String failureCode = null;
        for (String keyName : keyNames) {
            ProgramRegistration registration = new ProgramRegistration(source, keyName);
            try {
                UninstallRegistry.Entry entry = registry.read(source, keyName);
                String name = trimToNull(entry.displayName());
                if (name == null || trimToNull(entry.parentKeyName()) != null) {
                    unresolved.add(registration);
                    continue;
                }
                entries.add(new Entry(registration, name, trimToNull(entry.displayVersion()),
                        normalizeLocation(entry.installLocation())));
                count++;
            } catch (RegistryReadException e) {
                unresolved.add(registration);
                failureCode = e.code();
            }
        }
        return new SourceStatus(failureCode == null ? ScanStatus.SUCCESS : ScanStatus.PARTIAL_SUCCESS, failureCode, count);
    }

    /** 드라이브로 시작하는 절대 경로만 사용한다. 다른 값에서 위치를 추측하지 않는다. */
    private static String normalizeLocation(String location) {
        if (location == null) {
            return null;
        }
        String path = location.replace("\"", "").replace('/', '\\').strip();
        if (!path.matches("[A-Za-z]:\\\\.*")) {
            return null;
        }
        while (path.length() > 3 && path.endsWith("\\")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
