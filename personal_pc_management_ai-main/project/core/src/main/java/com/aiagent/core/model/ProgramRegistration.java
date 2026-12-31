package com.aiagent.core.model;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 설치 목록에서 프로그램이 등록된 위치. 이름과 달리 업데이트해도 대체로 유지되므로 같은 프로그램을 다시 찾는 데 사용한다.
 *
 * @param keyName 레지스트리 키 이름. 대소문자를 구분하지 않으므로 대문자로 통일한다
 */
public record ProgramRegistration(ProgramSource source, String keyName) {

    public ProgramRegistration {
        keyName = keyName.toUpperCase(Locale.ROOT);
    }

    /** DB에 저장할 문자열로 바꾼다. 키 이름에는 \를 쓸 수 없으므로 구분자로 사용한다. */
    public static String format(Collection<ProgramRegistration> registrations) {
        return registrations.stream().map(r -> r.source().name() + "\\" + r.keyName()).collect(Collectors.joining("\\"));
    }

    /** @param stored {@link #format}으로 만든 문자열. 등록 위치를 모르면 null */
    public static Set<ProgramRegistration> parse(String stored) {
        Set<ProgramRegistration> registrations = new LinkedHashSet<>();
        if (stored != null) {
            String[] parts = stored.split("\\\\");
            for (int i = 0; i < parts.length; i += 2) {
                registrations.add(new ProgramRegistration(ProgramSource.valueOf(parts[i]), parts[i + 1]));
            }
        }
        return registrations;
    }
}
