package com.aiagent.mcpserver.tool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.aiagent.core.privacy.PersonalDataMasker;


import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * 외부로 보낼 검색어를 검사한다. 위험한 형식을 찾아 막는 방식으로는 폴더 이름에 적힌 사람 이름이나 문서 제목을 구분할 수 없으므로,
 * 모든 단어가 미리 정한 목록에 있을 때만 허용한다.
 *
 * <p>허용하는 단어: search-terms.txt의 일반 용어, public-programs.txt의 공개된 프로그램 이름. 설치 목록이나 AppData에서 본
 * 이름은 회사 내부 프로그램이나 사용자가 정한 이름일 수 있고, 설치된 위치로는 공개된 이름인지 알 수 없으므로 허용하지 않는다.
 *
 * <p>목록에 있는 단어를 이어 붙여 만든 사적인 이름까지 구분하지는 못한다.
 */
@Component
class SearchQueryPolicy {

    private static final int MAX_LENGTH = 100;

    /** 경로, 이메일, 환경 변수, URL에 필요한 문자(\ / : @ % 등)와 제어 문자는 허용하지 않는다. */
    private static final String ALLOWED = "[\\p{L}\\p{N} .,_+#&()'!?-]+";
    private static final Set<String> KNOWN_WORDS = Stream.of("search-terms.txt", "public-programs.txt")
            .flatMap(SearchQueryPolicy::load).collect(Collectors.toUnmodifiableSet());

    private final PersonalDataMasker masker;

    SearchQueryPolicy(PersonalDataMasker masker) {
        this.masker = masker;
    }

    /**
     * 검색어를 외부로 보내도 되는지 확인한다.
     *
     * @return 외부로 보낼 검색어. 모양만 다른 문자(전각 문자 등)는 표준 문자로 바뀐다
     * @throws ToolException 형식이 잘못되었거나 안전하다고 확인하지 못한 경우. 메시지에 거부한 단어를 넣지 않는다
     */
    String verify(String query) {
        String text = query == null ? "" : Normalizer.normalize(query, Normalizer.Form.NFKC).strip();
        List<String> words = words(text).toList();
        if (words.isEmpty() || text.length() > MAX_LENGTH) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT, "검색어는 " + MAX_LENGTH + "자 이하의 단어여야 합니다.");
        }
        if (!text.matches(ALLOWED) || !text.equals(masker.text(text))) {
            throw new ToolException(ToolErrorCode.UNSAFE_QUERY,
                    "경로나 개인정보로 볼 수 있는 내용이 있어 검색하지 않았습니다. 널리 알려진 프로그램 이름과 일반 용어만 사용하세요."
                            + " 검색하지 않고 분석을 계속할 수 있습니다.");
        }
        if (!KNOWN_WORDS.containsAll(words)) {
            throw new ToolException(ToolErrorCode.UNSAFE_QUERY,
                    "공개된 프로그램 이름이나 일반 용어로 확인할 수 없는 단어가 있어 검색하지 않았습니다. 조사 없이 띄어 쓰거나,"
                            + " 검색하지 않고 분석을 계속하세요.");
        }
        return text;
    }

    private static Stream<String> words(String text) {
        return Arrays.stream(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .split("[^\\p{L}\\p{N}]+")).filter(word -> !word.isEmpty());
    }

    private static Stream<String> load(String file) {
        try {
            return new ClassPathResource(file).getContentAsString(StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.startsWith("#")).flatMap(SearchQueryPolicy::words);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
