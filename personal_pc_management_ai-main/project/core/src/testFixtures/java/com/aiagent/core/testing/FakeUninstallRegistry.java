package com.aiagent.core.testing;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.aiagent.core.model.ProgramSource;
import com.aiagent.core.program.RegistryReadException;
import com.aiagent.core.program.UninstallRegistry;

/** 메모리에 만든 설치 목록. 실제 레지스트리를 읽거나 바꾸지 않는다. */
public final class FakeUninstallRegistry implements UninstallRegistry {

    private final Map<ProgramSource, Map<String, Entry>> entries = new EnumMap<>(ProgramSource.class);
    private final Map<ProgramSource, String> failures = new EnumMap<>(ProgramSource.class);

    public void clear() {
        entries.clear();
        failures.clear();
    }

    public void install(ProgramSource source, String keyName, String name, String version, String location) {
        put(source, keyName, new Entry(name, version, location, null));
    }

    /** @param entry null이면 이 항목을 읽을 때 접근 거부로 실패한다 */
    public void put(ProgramSource source, String keyName, Entry entry) {
        entries.computeIfAbsent(source, key -> new LinkedHashMap<>()).put(keyName, entry);
    }

    public void remove(ProgramSource source, String keyName) {
        entries.get(source).remove(keyName);
    }

    /** 출처의 목록 전체를 읽지 못하게 한다. */
    public void fail(ProgramSource source, String code) {
        failures.put(source, code);
    }

    @Override
    public List<String> keyNames(ProgramSource source) throws RegistryReadException {
        if (failures.containsKey(source)) {
            throw new RegistryReadException(failures.get(source));
        }
        return List.copyOf(entries.getOrDefault(source, Map.of()).keySet());
    }

    @Override
    public Entry read(ProgramSource source, String keyName) throws RegistryReadException {
        Entry entry = entries.get(source).get(keyName);
        if (entry == null) {
            throw new RegistryReadException("WIN32_5");
        }
        return entry;
    }
}
