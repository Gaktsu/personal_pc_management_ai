package com.aiagent.mcpserver.search;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.aiagent.mcpserver.search.SearchException.Reason;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tavily Search API. 크레딧이 더 드는 기능을 사용하지 않도록 검색 옵션을 고정한다.
 *
 * <p>API Key는 Authorization 헤더로만 보낸다. 오류 응답의 본문은 읽지 않고, 예외와 로그에는 상태 코드와 예외 종류만 남긴다.
 * 리다이렉트는 따라가지 않으므로 다른 서버로 API Key가 전달되지 않는다.
 */
public class TavilySearchProvider implements SearchProvider {

    private static final Logger log = LoggerFactory.getLogger(TavilySearchProvider.class);
    private static final URI ENDPOINT = URI.create("https://api.tavily.com/search");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long CHECK_INTERVAL_MS = 100;

    private final SearchApiKey apiKey;
    private final URI endpoint;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public TavilySearchProvider(SearchApiKey apiKey) {
        this(apiKey, ENDPOINT, TIMEOUT);
    }

    /** 테스트에서 모의 서버를 사용할 때만 주소를 바꾼다. API Key가 전달되는 곳이므로 설정으로는 바꿀 수 없게 한다. */
    TavilySearchProvider(SearchApiKey apiKey, URI endpoint, Duration timeout) {
        this.apiKey = apiKey;
        this.endpoint = endpoint;
        this.timeout = timeout;
    }

    @Override
    public String name() {
        return "TAVILY";
    }

    /** search_depth=basic은 결과 수와 관계없이 1크레딧이다. */
    @Override
    public int creditsPerSearch() {
        return 1;
    }

    @Override
    public int freeCreditsPerMonth() {
        return 1000;
    }

    @Override
    public boolean isConfigured() {
        return key().isPresent();
    }

    /** 헤더에 넣을 수 없는 값은 사용하지 않는다. 그대로 넣으면 HTTP 클라이언트의 예외 메시지에 API Key가 노출된다. */
    private Optional<String> key() {
        return apiKey.find().map(String::strip).filter(key -> key.matches("[\\x21-\\x7E]+"));
    }

    @Override
    public List<SearchResult> search(String query, int maxResults, Runnable check) {
        String key = key().orElseThrow(() -> new SearchException(Reason.NOT_CONFIGURED, "API Key가 설정되지 않음"));
        String body = JsonMapper.shared().writeValueAsString(Map.of(
                "query", query,
                "search_depth", "basic",
                "auto_parameters", false,
                "max_results", maxResults,
                "include_answer", false,
                "include_images", false,
                "include_raw_content", false));
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = send(request, check);
        if (response.statusCode() != 200) {
            log.warn("Tavily 검색 실패: HTTP {}", response.statusCode());
            throw new SearchException(reasonOf(response.statusCode()), "HTTP " + response.statusCode());
        }
        return parse(response.body(), maxResults);
    }

    private HttpResponse<String> send(HttpRequest request, Runnable check) {
        long deadline = System.nanoTime() + timeout.toNanos();
        CompletableFuture<HttpResponse<String>> running =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            while (System.nanoTime() < deadline) {
                check.run();
                try {
                    return running.get(CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    // 아직 응답을 기다리는 중이다. 취소되었는지 다시 확인한다.
                }
            }
            log.warn("Tavily 검색 실패: 응답 시간 초과");
            throw new SearchException(Reason.TIMEOUT, "응답 시간 초과");
        } catch (ExecutionException e) {
            String cause = e.getCause() instanceof IOException ? e.getCause().getClass().getSimpleName() : "통신 오류";
            log.warn("Tavily 검색 실패: {}", cause);
            throw new SearchException(Reason.UNAVAILABLE, cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SearchException(Reason.UNAVAILABLE, "검색이 중단됨");
        } finally {
            // 이미 끝났으면 영향이 없다. 끝나지 않았으면 연결을 닫는다.
            running.cancel(true);
        }
    }

    /** 432는 요금제나 Key의 한도, 433은 종량제 한도 초과이다. 429는 짧은 시간에 너무 많이 호출한 경우이다. */
    private static Reason reasonOf(int status) {
        if (status == 432 || status == 433) {
            return Reason.LIMIT_EXCEEDED;
        }
        return status == 429 || status >= 500 ? Reason.UNAVAILABLE : Reason.REJECTED;
    }

    private static List<SearchResult> parse(String body, int maxResults) {
        JsonNode results;
        try {
            results = JsonMapper.shared().readTree(body).path("results");
        } catch (JacksonException e) {
            throw invalidResponse();
        }
        if (!results.isArray()) {
            throw invalidResponse();
        }
        List<SearchResult> found = new ArrayList<>();
        for (JsonNode result : results) {
            if (found.size() == maxResults) {
                break;
            }
            found.add(new SearchResult(result.path("title").asString(""), result.path("content").asString(""),
                    result.path("url").asString("")));
        }
        return found;
    }

    private static SearchException invalidResponse() {
        log.warn("Tavily 검색 실패: 응답 형식 오류");
        return new SearchException(Reason.UNAVAILABLE, "응답 형식 오류");
    }
}
