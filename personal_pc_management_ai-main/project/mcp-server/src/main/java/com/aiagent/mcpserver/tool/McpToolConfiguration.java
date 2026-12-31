package com.aiagent.mcpserver.tool;

import java.util.Map;
import java.util.Optional;

import com.aiagent.core.model.RequestBudget;
import com.aiagent.core.privacy.PersonalDataMasker;
import com.aiagent.core.program.ProgramLocations;
import com.aiagent.mcpserver.search.SearchProperties;
import com.aiagent.mcpserver.search.SearchProvider;
import com.aiagent.mcpserver.search.TavilySearchProvider;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse;
import io.modelcontextprotocol.server.McpServer.SyncSpecification;

import org.springframework.ai.mcp.customizer.McpServerCustomizer;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** MCP로 공개하는 도구의 전체 목록. 여기에 등록하지 않은 기능은 에이전트가 호출할 수 없다. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SearchProperties.class)
class McpToolConfiguration {

    @Bean
    ToolCallbackProvider tools(TargetTools targets, InstalledProgramTool programs, RelatedPathTool relatedPaths,
            AnalysisContextTool context, SearchInformationTool search, SubmissionTools submissions) {
        return MethodToolCallbackProvider.builder().toolObjects(targets, programs, relatedPaths, context, search, submissions)
                .build();
    }

    /**
     * 형식이 잘못된 입력은 도구를 실행하기 전에 SDK가 거부하므로 ToolGuard를 거치지 않는다. 이런 호출도 잘못된 입력의 횟수에
     * 포함하고, SDK가 로그와 응답에 넣는 오류 메시지의 개인정보를 가린다.
     */
    @Bean
    McpServerCustomizer<SyncSpecification<?>> invalidInputCounter(ToolGuard guard, PersonalDataMasker masker) {
        JsonSchemaValidator validator = McpJsonDefaults.getSchemaValidator();
        return server -> server.jsonSchemaValidator((schema, input) -> {
            ValidationResponse response = validator.validate(schema, input);
            if (response.valid()) {
                return response;
            }
            guard.recordInvalidInput(isSubmission(schema) ? RequestBudget.INVALID_SUBMISSION : RequestBudget.INVALID_INPUT);
            return ValidationResponse.asInvalid(masker.text(response.errorMessage()));
        });
    }

    /** 검사기는 도구 이름을 받지 않으므로 제출 도구에만 있는 입력 항목으로 구분한다. */
    private static boolean isSubmission(Map<String, Object> schema) {
        return schema.get("properties") instanceof Map<?, ?> properties && properties.containsKey("submissionId");
    }

    /** 다른 검색 서비스를 사용하려면 이 구현을 바꾼다. API Key가 없어도 서버는 시작되고 외부 검색만 사용할 수 없다. */
    @Bean
    SearchProvider searchProvider() {
        return new TavilySearchProvider(() -> Optional.ofNullable(System.getenv("TAVILY_API_KEY")));
    }

    @Bean
    PersonalDataMasker personalDataMasker() {
        return PersonalDataMasker.forCurrentUser();
    }

    @Bean
    ProgramLocations programLocations() {
        return ProgramLocations.forCurrentUser();
    }
}
