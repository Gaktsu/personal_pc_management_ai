package com.aiagent.mcpserver.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import com.aiagent.mcpserver.search.SearchException.Reason;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 이 PC에서 실행한 모의 서버로 Tavily API 통신을 검증한다. 실제 외부 서비스에는 접속하지 않는다. */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(30)
class TavilySearchProviderTest {

    private static final String KEY = "tvly-SECRET-do-not-leak";
    private static final Runnable NO_CHECK = () -> {
    };

    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private volatile int status = 200;
    private volatile String body = "{\"results\": []}";
    private volatile String location;
    private volatile boolean hang;
    private volatile String authorization;
    private volatile String method;
    private volatile JsonNode sent;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::respond);
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private void respond(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        method = exchange.getRequestMethod();
        authorization = exchange.getRequestHeaders().getFirst("Authorization");
        sent = JsonMapper.shared().readTree(exchange.getRequestBody().readAllBytes());
        if (hang) {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (location != null) {
            exchange.getResponseHeaders().add("Location", location);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void 무료_범위의_옵션만_보내고_제목과_발췌문과_출처를_반환한다() {
        body = """
                {"query": "q", "answer": "AI 답변", "images": ["i"], "results": [
                  {"title": "크롬 캐시", "url": "https://example.com/a", "content": "발췌문", "score": 0.9, "raw_content": "본문"}]}""";

        List<SearchResult> results = provider(KEY).search("Chrome 캐시", 5, NO_CHECK);

        assertThat(results).containsExactly(new SearchResult("크롬 캐시", "발췌문", "https://example.com/a"));
        assertThat(method).isEqualTo("POST");
        assertThat(authorization).isEqualTo("Bearer " + KEY);
        assertThat(sent).isEqualTo(JsonMapper.shared().readTree("""
                {"query": "Chrome 캐시", "search_depth": "basic", "auto_parameters": false, "max_results": 5,
                 "include_answer": false, "include_images": false, "include_raw_content": false}"""));
    }

    @Test
    void 결과가_없으면_빈_목록이고_요청보다_많으면_잘라낸다() {
        assertThat(provider(KEY).search("q", 5, NO_CHECK)).isEmpty();

        body = "{\"results\": [" + "{\"title\": \"t\", \"url\": \"u\", \"content\": \"c\"},".repeat(6) + "{}]}";
        assertThat(provider(KEY).search("q", 5, NO_CHECK)).hasSize(5);
    }

    @ParameterizedTest
    @CsvSource({"400,REJECTED", "401,REJECTED", "422,REJECTED", "429,UNAVAILABLE", "432,LIMIT_EXCEEDED",
            "433,LIMIT_EXCEEDED", "500,UNAVAILABLE", "503,UNAVAILABLE"})
    void HTTP_오류를_구분하고_다시_시도하지_않으며_API_Key와_본문을_노출하지_않는다(int code, Reason reason, CapturedOutput output) {
        status = code;
        body = "{\"detail\": {\"error\": \"bad key " + KEY + "\"}}";

        Throwable thrown = catchThrowable(() -> provider(KEY).search("비밀 검색어", 5, NO_CHECK));

        assertFailed(thrown, reason, output);
        assertThat(output.getAll()).contains("HTTP " + code).doesNotContain("비밀 검색어");
        assertThat(calls).hasValue(1);
    }

    @Test
    void 리다이렉트를_따라가지_않는다(CapturedOutput output) {
        status = 307;
        location = "http://localhost:" + server.getAddress().getPort() + "/other";

        assertFailed(catchThrowable(() -> provider(KEY).search("q", 5, NO_CHECK)), Reason.REJECTED, output);
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html>", "{}", "{\"results\": 1}", "[]"})
    void 응답_형식이_다르면_결과_없음이_아니라_오류이다(String invalid) {
        body = invalid;

        assertThatThrownBy(() -> provider(KEY).search("q", 5, NO_CHECK)).isInstanceOfSatisfying(SearchException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.UNAVAILABLE));
    }

    @Test
    void 연결할_수_없으면_네트워크_오류이다(CapturedOutput output) {
        TavilySearchProvider provider = provider(KEY);
        server.stop(0);

        assertFailed(catchThrowable(() -> provider.search("q", 5, NO_CHECK)), Reason.UNAVAILABLE, output);
    }

    @Test
    void 응답하지_않으면_제한_시간에_중단한다(CapturedOutput output) {
        hang = true;

        assertFailed(catchThrowable(() -> provider(KEY).search("q", 5, NO_CHECK)), Reason.TIMEOUT, output);
    }

    @Test
    void 기다리는_동안_검사가_실패하면_통신을_중단하고_그_예외를_전달한다() {
        hang = true;
        IllegalStateException cancelled = new IllegalStateException("취소");
        SearchProvider provider = new TavilySearchProvider(() -> Optional.of(KEY), endpoint(), Duration.ofMinutes(5));

        assertThatThrownBy(() -> provider.search("q", 5, () -> {
            if (calls.get() > 0) {
                throw cancelled;
            }
        })).isSameAs(cancelled);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "tvly-SECRET-do-not-leak\nX", "tvly-SECRET-do-not-leak 한글"})
    void API_Key가_없거나_헤더에_넣을_수_없으면_호출하지_않는다(String key, CapturedOutput output) {
        assertThat(provider(key).isConfigured()).isFalse();

        assertFailed(catchThrowable(() -> provider(key).search("q", 5, NO_CHECK)), Reason.NOT_CONFIGURED, output);
        assertThat(calls).hasValue(0);
    }

    private TavilySearchProvider provider(String key) {
        return new TavilySearchProvider(() -> Optional.ofNullable(key), endpoint(), Duration.ofSeconds(2));
    }

    private URI endpoint() {
        return URI.create("http://localhost:" + server.getAddress().getPort() + "/search");
    }

    private static void assertFailed(Throwable thrown, Reason reason, CapturedOutput output) {
        assertThat(thrown).isInstanceOfSatisfying(SearchException.class, e -> assertThat(e.reason()).isEqualTo(reason));
        StringWriter trace = new StringWriter();
        thrown.printStackTrace(new PrintWriter(trace));
        assertThat(trace.toString()).doesNotContain("SECRET");
        assertThat(output.getAll()).doesNotContain("SECRET");
    }
}
