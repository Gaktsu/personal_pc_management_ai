package com.aiagent.core.program;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 프로그램과 관련된 경로의 위치 규칙. 경로 문자열만 계산하며 파일 시스템의 존재 여부와 시스템 보호 규칙은 검사하지 않는다.
 *
 * <p>목록을 훑어 비슷한 이름을 찾지 않고, 이름으로 만든 정해진 경로만 후보로 삼는다.
 */
public final class ProgramLocations {

    private static final int MAX_DEPTH = 4;
    private static final int MAX_LENGTH = 200;

    /** 여러 프로그램이 함께 사용하거나 뜻이 넓어 프로그램을 구분하는 근거가 될 수 없는 이름 */
    private static final Set<String> GENERIC_NAMES = Set.of("app", "apps", "application", "applications", "bin", "cache",
            "client", "common", "common files", "commonfiles", "current", "data", "desktop", "files", "install",
            "installshield installation information", "lib", "local", "locallow", "microsoft", "microsoft shared", "package",
            "package cache", "packages", "program", "program files", "program files (x86)", "programdata", "programs", "roaming",
            "appdata", "setup", "shared", "system", "temp", "tmp", "update", "user", "users", "windows", "windowsapps", "x64",
            "x86");

    private static final Pattern INVALID_NAME = Pattern.compile("[<>:\"|?*%\\p{Cntrl}]|[. ]$|^ |^\\.{1,2}$");
    private static final Pattern RESERVED_NAME = Pattern.compile("(?i)(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?");
    /** 이름 뒤의 괄호, 버전, 비트 수. 예: "7-Zip 23.01 (x64)"의 " 23.01 (x64)" */
    private static final Pattern VERSION_SUFFIX = Pattern.compile("(?i)\\s+(\\(|v?\\d|version\\b|x64\\b|x86\\b|64-bit|32-bit|-\\s).*$");

    private final Map<KnownLocation, Path> bases;
    private final Path userHome;

    /**
     * @param bases 사전 정의 위치의 실제 경로. 확인하지 못한 위치는 넣지 않는다
     * @param userHome 현재 사용자의 프로필 폴더
     */
    public ProgramLocations(Map<KnownLocation, Path> bases, Path userHome) {
        this.bases = new EnumMap<>(KnownLocation.class);
        this.bases.putAll(bases);
        this.userHome = userHome;
    }

    /** 현재 Windows 사용자의 위치를 환경 변수에서 읽는다. 존재하지 않는 위치는 제외한다. */
    public static ProgramLocations forCurrentUser() {
        Map<KnownLocation, Path> bases = new EnumMap<>(KnownLocation.class);
        put(bases, KnownLocation.PROGRAM_FILES, System.getenv("ProgramFiles"), "");
        put(bases, KnownLocation.PROGRAM_FILES_X86, System.getenv("ProgramFiles(x86)"), "");
        put(bases, KnownLocation.PROGRAM_DATA, System.getenv("ProgramData"), "");
        put(bases, KnownLocation.LOCAL_APP_DATA, System.getenv("LOCALAPPDATA"), "");
        put(bases, KnownLocation.LOCAL_LOW_APP_DATA, System.getenv("LOCALAPPDATA"), "..\\LocalLow");
        put(bases, KnownLocation.ROAMING_APP_DATA, System.getenv("APPDATA"), "");
        return new ProgramLocations(bases, Path.of(System.getProperty("user.home")));
    }

    private static void put(Map<KnownLocation, Path> bases, KnownLocation location, String path, String relative) {
        if (path == null || path.isBlank()) {
            return;
        }
        try {
            bases.put(location, Path.of(path).resolve(relative).normalize().toRealPath());
        } catch (IOException | InvalidPathException e) {
            // 확인할 수 없는 위치는 후보로 사용하지 않는다.
        }
    }

    /** 설치 목록의 위치 문자열을 경로로 바꾼다. 경로로 해석할 수 없으면 null이다. */
    public static Path parse(String location) {
        try {
            Path path = Path.of(location).normalize();
            return path.isAbsolute() ? path : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /**
     * 프로그램 이름과 설치 위치로 정해지는 관련 경로를 구한다. 상위 경로가 먼저 나온다.
     *
     * @param programName 설치 목록의 프로그램 이름
     * @param installLocation 설치 위치. 모르거나 사용할 수 없으면 null
     */
    public List<Path> namedPaths(String programName, Path installLocation) {
        Set<Path> relatives = new LinkedHashSet<>();
        String name = VERSION_SUFFIX.matcher(programName).replaceFirst("").strip();
        addRelative(relatives, name);
        addRelative(relatives, name.replace(" ", ""));
        int space = name.indexOf(' ');
        if (space > 0) {
            // 제조사 폴더 아래에 저장하는 경우. 예: Google Chrome → Google\Chrome
            addRelative(relatives, name.substring(0, space), name.substring(space + 1).strip());
        }
        if (installLocation != null && installLocation.getNameCount() > 0) {
            addRelative(relatives, installLocation.getFileName().toString());
            for (Path base : programBases()) {
                if (installLocation.startsWith(base) && installLocation.getNameCount() >= base.getNameCount() + 2) {
                    Path below = base.relativize(installLocation);
                    addRelative(relatives, below.getName(0).toString(), below.getName(1).toString());
                }
            }
        }
        Set<Path> paths = new LinkedHashSet<>();
        for (Path relative : relatives) {
            bases.values().forEach(base -> paths.add(base.resolve(relative)));
            if (bases.containsKey(KnownLocation.LOCAL_APP_DATA)) {
                paths.add(localPrograms().resolve(relative));
            }
        }
        return paths.stream().sorted((a, b) -> Integer.compare(a.getNameCount(), b.getNameCount())).toList();
    }

    /** 마지막 이름이 프로그램을 구분할 수 있을 때만 추가한다. */
    private static void addRelative(Set<Path> relatives, String... names) {
        for (String name : names) {
            if (!isValidName(name)) {
                return;
            }
        }
        if (isDistinctive(names[names.length - 1])) {
            relatives.add(Path.of(names[0], List.of(names).subList(1, names.length).toArray(String[]::new)));
        }
    }

    /**
     * 에이전트가 제안한 상대 경로를 실제 경로로 바꾼다.
     *
     * @param relativePath 위치 아래의 상대 경로. 상위 이동, 드라이브, 와일드카드, 환경 변수, 짧은 이름을 허용하지 않는다
     * @return 실제 경로. 이 PC에 없는 위치이면 null
     * @throws IllegalArgumentException 형식이 잘못된 경우
     */
    public Path resolve(KnownLocation location, String relativePath) {
        if (location == null || relativePath == null || relativePath.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("위치와 " + MAX_LENGTH + "자 이하의 상대 경로가 필요합니다.");
        }
        String[] names = relativePath.split("[\\\\/]", -1);
        if (names.length > MAX_DEPTH) {
            throw new IllegalArgumentException("상대 경로는 " + MAX_DEPTH + "단계 이하여야 합니다.");
        }
        Path base = bases.get(location);
        Path path = base;
        for (String name : names) {
            // 짧은 이름(PROGRA~1)은 다른 폴더를 가리킬 수 있으므로 받지 않는다.
            if (!isValidName(name) || name.matches(".*~\\d+.*")) {
                throw new IllegalArgumentException("상대 경로에 사용할 수 없는 이름이 있습니다.");
            }
            path = path == null ? null : path.resolve(name);
        }
        return path;
    }

    /**
     * 프로그램 하나의 경로로 보기에 너무 넓거나, 다른 사용자의 경로이면 false이다.
     * 드라이브 루트, 사전 정의 위치와 그 상위, 사용자 프로필과 바로 아래의 개인 폴더, 공용 폴더(예: Common Files)가 해당한다.
     */
    public boolean isAcceptable(Path path) {
        if (path.getNameCount() == 0 || userHome.startsWith(path) || path.equals(localPrograms())
                || bases.values().stream().anyMatch(base -> base.startsWith(path)) || isShared(path)) {
            return false;
        }
        if (path.startsWith(userHome)) {
            return path.getNameCount() > userHome.getNameCount() + 1;
        }
        return userHome.getParent() == null || !path.startsWith(userHome.getParent());
    }

    /** 위치 아래의 이름이 모두 뜻이 넓어 어느 프로그램의 폴더인지 알 수 없으면 여러 프로그램이 함께 쓰는 폴더로 본다. */
    private boolean isShared(Path path) {
        int known = Stream.concat(bases.values().stream(), Stream.of(userHome)).filter(path::startsWith)
                .mapToInt(Path::getNameCount).max().orElse(0);
        return deepestDistinctive(path.subpath(known, path.getNameCount())) == null;
    }

    /** 프로그램을 구분할 수 있는 가장 아래 이름. 모두 뜻이 넓은 이름이면 null이다. */
    private static String deepestDistinctive(Path path) {
        for (int i = path.getNameCount() - 1; i >= 0; i--) {
            if (isDistinctive(path.getName(i).toString())) {
                return path.getName(i).toString();
            }
        }
        return null;
    }

    /**
     * 경로가 가리키는 폴더의 이름이 텍스트에 단어로 나오는지 확인한다. 제조사 폴더의 이름만 나오면 그 아래에 있는 다른 프로그램의
     * 폴더일 수 있으므로, 프로그램을 구분할 수 있는 가장 아래 이름을 확인한다.
     */
    public static boolean isNamed(Path path, Collection<String> texts) {
        String name = deepestDistinctive(path);
        return name != null && isWordIn(name, texts);
    }

    /** 버전 표기를 뗀 프로그램 이름이 텍스트에 단어로 나오는지 확인한다. */
    public static boolean isProgramMentioned(String programName, Collection<String> texts) {
        String name = VERSION_SUFFIX.matcher(programName).replaceFirst("").strip();
        return isDistinctive(name) && isWordIn(name, texts);
    }

    /** 경로를 이루는 이름 중 하나가 텍스트에 단어로 나오는지 확인한다. 뜻이 넓은 이름은 무시한다. */
    public static boolean isMentioned(Path path, Collection<String> texts) {
        for (Path part : path) {
            String name = part.toString();
            if (isDistinctive(name) && isWordIn(name, texts)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWordIn(String name, Collection<String> texts) {
        // 한글이 아닌 이름은 바로 뒤에 조사가 붙을 수 있으므로 한글을 단어의 경계로 본다. 예: "Acme를"
        String letter = Character.UnicodeScript.of(name.codePointBefore(name.length())) == Character.UnicodeScript.HANGUL
                ? "[\\p{L}\\p{N}]" : "[\\p{L}\\p{N}&&[^\\p{IsHangul}]]";
        Pattern word = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name) + "(?!" + letter + ")",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return texts.stream().anyMatch(text -> word.matcher(text).find());
    }

    private static boolean isDistinctive(String name) {
        return name.length() >= 2 && !GENERIC_NAMES.contains(name.toLowerCase(Locale.ROOT))
                && !name.matches("[\\d.\\-_ ]+");
    }

    private static boolean isValidName(String name) {
        return !name.isEmpty() && !name.contains("\\") && !name.contains("/") && !INVALID_NAME.matcher(name).find()
                && !RESERVED_NAME.matcher(name).matches();
    }

    private List<Path> programBases() {
        return Stream.of(bases.get(KnownLocation.PROGRAM_FILES),
                bases.get(KnownLocation.PROGRAM_FILES_X86), localPrograms()).filter(Objects::nonNull).toList();
    }

    private Path localPrograms() {
        Path local = bases.get(KnownLocation.LOCAL_APP_DATA);
        return local == null ? null : local.resolve("Programs");
    }
}
