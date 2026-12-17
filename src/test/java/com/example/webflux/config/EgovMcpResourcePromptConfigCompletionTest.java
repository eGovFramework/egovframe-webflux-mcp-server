package com.example.webflux.config;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.example.webflux.service.EgovDocumentSearchService;

import io.modelcontextprotocol.spec.McpSchema.CompleteResult;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 파일명 자동완성이 MCP completion 규격의 후보 수 상한(100개)을 지키는지 확인한다.
 */
class EgovMcpResourcePromptConfigCompletionTest {

    private EgovMcpResourcePromptConfig configWith(List<String> names) {
        EgovDocumentSearchService searchService = mock(EgovDocumentSearchService.class);
        when(searchService.listIndexedFilenames()).thenReturn(Mono.just(names));
        return new EgovMcpResourcePromptConfig(searchService);
    }

    @Test
    @DisplayName("후보가 100개를 넘으면 앞 100개만 보내고 전체 개수와 hasMore 를 알린다")
    void limitsToHundred() {
        List<String> names = IntStream.range(0, 150)
                .mapToObj(i -> String.format("doc-%03d.md", i))
                .toList();

        CompleteResult result = configWith(names).completeFilename("doc").block();

        assertThat(result.completion().values()).hasSize(EgovMcpResourcePromptConfig.MAX_COMPLETION_VALUES)
                .startsWith("doc-000.md")
                .endsWith("doc-099.md");
        assertThat(result.completion().total()).isEqualTo(150);
        assertThat(result.completion().hasMore()).isTrue();
    }

    @Test
    @DisplayName("100개 이하이면 전부 보내고 hasMore 는 false 다")
    void returnsAllWhenWithinLimit() {
        CompleteResult result = configWith(List.of("b.pdf", "a.md", "Guide.hwp"))
                .completeFilename("")
                .block();

        assertThat(result.completion().values()).containsExactly("Guide.hwp", "a.md", "b.pdf");
        assertThat(result.completion().total()).isEqualTo(3);
        assertThat(result.completion().hasMore()).isFalse();
    }

    @Test
    @DisplayName("접두어는 대소문자를 구분하지 않고 거른다")
    void filtersByPrefixIgnoringCase() {
        CompleteResult result = configWith(List.of("Report-2026.pdf", "report-2025.pdf", "memo.txt"))
                .completeFilename("REP")
                .block();

        assertThat(result.completion().values()).containsExactly("Report-2026.pdf", "report-2025.pdf");
        assertThat(result.completion().hasMore()).isFalse();
    }
}
