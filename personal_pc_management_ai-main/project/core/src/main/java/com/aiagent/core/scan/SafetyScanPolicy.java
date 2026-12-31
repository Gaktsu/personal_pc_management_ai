package com.aiagent.core.scan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 허용된 탐색 범위와 Windows 시스템 보호 규칙을 함께 적용하는 정책. Windows에서만 사용할 수 있다. */
public final class SafetyScanPolicy implements ScanPolicy {

    private final List<Path> allowedPaths;
    private final SystemProtectionRules rules;

    /**
     * 허용 범위를 고정한다. 링크인 경로는 이 시점의 실제 경로도 함께 허용하며, 이후 링크가 다른 곳을 가리키면 차단된다.
     *
     * @param allowedRoots 탐색을 허용할 디렉토리. LLM 입력이 아니라 신뢰할 수 있는 요청 설정에서 가져와야 한다
     */
    public SafetyScanPolicy(Collection<Path> allowedRoots) {
        this(allowedRoots, new SystemProtectionRules(systemRoot()));
    }

    SafetyScanPolicy(Collection<Path> allowedRoots, SystemProtectionRules rules) {
        this(rules, withRealPaths(allowedRoots));
    }

    private SafetyScanPolicy(SystemProtectionRules rules, Set<Path> allowed) {
        this.allowedPaths = List.copyOf(allowed);
        this.rules = rules;
    }

    /**
     * 이미 해석해 저장해 둔 실제 경로로 정책을 만든다. 링크를 다시 해석하지 않으므로, 저장한 뒤 경로가 링크로 바뀌었다면
     * 링크가 가리키는 곳은 허용되지 않는다.
     *
     * @param realRoot 요청을 만들 때 저장한 실제 경로
     * @return 해당 경로와 그 하위만 허용하는 정책
     */
    public static SafetyScanPolicy forStoredRoot(Path realRoot) {
        return new SafetyScanPolicy(new SystemProtectionRules(systemRoot()), Set.of(normalize(realRoot)));
    }

    private static Set<Path> withRealPaths(Collection<Path> roots) {
        Set<Path> allowed = new LinkedHashSet<>();
        for (Path root : roots) {
            allowed.add(normalize(root));
            try {
                allowed.add(root.toRealPath());
            } catch (IOException e) {
                // 해석할 수 없는 경로는 지정된 경로만 허용한다.
            }
        }
        return allowed;
    }

    @Override
    public ScanDecision inspect(Path path) {
        Path normalized = normalize(path);
        if (allowedPaths.stream().noneMatch(normalized::startsWith)) {
            return ScanDecision.OUT_OF_SCOPE;
        }
        return switch (rules.classify(normalized)) {
            case PROTECTED -> ScanDecision.PROTECTED;
            case UNKNOWN -> ScanDecision.UNKNOWN;
            case GENERAL -> ScanDecision.GENERAL;
        };
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static Path systemRoot() {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null) {
            throw new IllegalStateException("Windows 설치 경로를 확인할 수 없습니다");
        }
        return Path.of(systemRoot);
    }
}
