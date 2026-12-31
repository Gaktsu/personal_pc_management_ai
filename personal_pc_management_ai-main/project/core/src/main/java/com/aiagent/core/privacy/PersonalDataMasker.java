package com.aiagent.core.privacy;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 외부(LLM, 로그)로 내보내는 경로와 문자열에서 개인정보를 가린다. 원래 값으로 되돌리는 기능은 없으며,
 * 실제 경로는 대상 ID로만 찾을 수 있다.
 *
 * <p>사용자 프로필 폴더 이름, 현재 계정과 PC 이름, 이메일, 전화번호, 주민등록번호, 계정 SID를 가린다.
 * 그 밖의 폴더 이름에 사용자가 직접 적은 개인정보는 구분할 수 없다.
 */
public final class PersonalDataMasker {

    static final String USER = "<USER>";

    /** 특정 사용자를 나타내지 않는 프로필 폴더 */
    private static final Set<String> SHARED_PROFILES = Set.of("public", "default", "default user", "all users");

    /** 계정 이름이어도 "User Data"처럼 일반 단어로 쓰이므로 프로필 폴더 위치에서만 가리는 이름 */
    private static final Set<String> COMMON_NAMES = Set.of("user", "users", "admin", "administrator", "owner", "guest",
            "default", "public", "test", "system", "windows", "home", "desktop");

    /** 문장 안의 프로필 경로. 뒤에 경로가 이어지면 공백을 포함한 이름 전체를, 아니면 공백 전까지를 이름으로 본다. */
    private static final Pattern PROFILE = Pattern.compile(
            "(?i)(\\bUsers[\\\\/]+)([^\\\\/:*?\"<>|\\r\\n]+(?=[\\\\/])|[^\\\\/:*?\"<>|\\s]+)");

    private record Rule(Pattern pattern, String replacement) {
    }

    private static final List<Rule> COMMON_RULES = List.of(
            new Rule(Pattern.compile("[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}-]+(\\.[\\p{L}\\p{N}-]+)+"), "<EMAIL>"),
            new Rule(Pattern.compile("(?i)S-1-5-21(-\\d+)+"), "<SID>"),
            new Rule(Pattern.compile("(?<!\\d)\\d{6}-[1-8]\\d{6}(?!\\d)"), "<ID_NUMBER>"),
            new Rule(Pattern.compile("(?<!\\d)01\\d[-. ]\\d{3,4}[-. ]\\d{4}(?!\\d)"), "<PHONE>"));

    private final List<Pattern> accountNames;

    /** @param accountNames 어디에 나오든 가릴 계정·PC 이름. 일반 단어와 한 글자 이름은 무시한다 */
    public PersonalDataMasker(Collection<String> accountNames) {
        this.accountNames = accountNames.stream().filter(Objects::nonNull).map(String::strip)
                .filter(name -> name.length() > 1 && !COMMON_NAMES.contains(name.toLowerCase(Locale.ROOT)))
                .distinct().map(PersonalDataMasker::accountPattern).toList();
    }

    /** 현재 Windows 계정과 PC 이름을 가리는 객체를 만든다. */
    public static PersonalDataMasker forCurrentUser() {
        Path home = Path.of(System.getProperty("user.home")).getFileName();
        return new PersonalDataMasker(Stream.of(System.getProperty("user.name"), home == null ? null : home.toString(),
                System.getenv("COMPUTERNAME")).filter(Objects::nonNull).toList());
    }

    /** 짧은 영문 이름은 다른 단어의 일부일 수 있으므로 단어 단위로만 찾는다. */
    private static Pattern accountPattern(String name) {
        boolean shortAscii = name.length() < 5 && name.chars().allMatch(c -> c < 128);
        String quoted = Pattern.quote(name);
        return Pattern.compile(shortAscii ? "(?<![A-Za-z0-9])" + quoted + "(?![A-Za-z0-9])" : quoted,
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /**
     * 절대 경로에서 개인정보를 가린다. 폴더 구조와 개수는 유지한다.
     *
     * @param path 실제 경로. null이면 null을 반환한다
     */
    public String path(String path) {
        if (path == null) {
            return null;
        }
        String[] names = path.split("\\\\", -1);
        for (int i = 0; i < names.length; i++) {
            boolean profile = i > 0 && names[i - 1].equalsIgnoreCase("Users") && !names[i].isEmpty()
                    && !SHARED_PROFILES.contains(names[i].toLowerCase(Locale.ROOT));
            names[i] = profile ? USER : applyRules(names[i]);
        }
        return String.join("\\", names);
    }

    /**
     * 경로의 마지막 이름을 가려서 반환한다. 프로필 폴더인지는 상위 폴더를 봐야 알 수 있으므로 이름만 따로 가리지 않는다.
     *
     * @param path 실제 경로. 드라이브 루트이면 루트 자체를 반환한다
     */
    public String nameOf(String path) {
        String masked = path(path);
        int separator = masked.lastIndexOf('\\');
        return separator == masked.length() - 1 ? masked : masked.substring(separator + 1);
    }

    /** 경로가 섞여 있을 수 있는 문장에서 개인정보를 가린다. null이면 null을 반환한다. */
    public String text(String text) {
        if (text == null) {
            return null;
        }
        return applyRules(PROFILE.matcher(text).replaceAll(match ->
                SHARED_PROFILES.contains(match.group(2).toLowerCase(Locale.ROOT))
                        ? Matcher.quoteReplacement(match.group()) : quoteProfile(match.group(1))));
    }

    private static String quoteProfile(String prefix) {
        return Matcher.quoteReplacement(prefix + USER);
    }

    private String applyRules(String value) {
        String masked = value;
        for (Rule rule : COMMON_RULES) {
            masked = rule.pattern().matcher(masked).replaceAll(rule.replacement());
        }
        for (Pattern name : accountNames) {
            masked = name.matcher(masked).replaceAll(USER);
        }
        return masked;
    }
}
