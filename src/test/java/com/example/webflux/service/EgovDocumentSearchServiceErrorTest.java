package com.example.webflux.service;

import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springaicommunity.mcp.method.tool.AsyncMcpToolMethodCallback;
import org.springaicommunity.mcp.method.tool.ReturnMode;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.PlatformTransactionManager;

import com.example.webflux.model.DocumentMetadata;
import com.example.webflux.repository.DocumentMetadataRepository;
import com.example.webflux.service.impl.EgovDocumentSearchServiceImpl;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DB 나 벡터 저장소가 실패했을 때 도구, 리소스, 자동완성이 각각 정해진 방식으로 응답하는지 확인한다.
 *
 * 도구는 mcp-annotations 의 콜백을 거쳐 호출해 클라이언트가 실제로 받는 isError 값을 본다.
 * 실패를 정상 결과로 돌려주면 DB 장애가 "인덱싱된 문서가 없습니다" 같은 답으로 바뀐다.
 */
class EgovDocumentSearchServiceErrorTest {

    /** 응답에 실리면 안 되는 내부 정보. 예외 메시지에 넣어 두고 응답에 나오지 않는지 본다. */
    private static final String INTERNAL_DETAIL = "Connection refused: 10.0.0.5:5434";

    private final VectorStore vectorStore = mock(VectorStore.class);
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final DocumentMetadataRepository repository = mock(DocumentMetadataRepository.class);
    private final EgovDocumentSearchServiceImpl service = new EgovDocumentSearchServiceImpl(
            vectorStore, jdbcTemplate, mock(PlatformTransactionManager.class), repository);

    private void aggregationFails() {
        doThrow(new DataAccessResourceFailureException(INTERNAL_DETAIL))
                .when(jdbcTemplate).query(anyString(), any(RowCallbackHandler.class));
    }

    private void aggregationReturns(Map<String, Long> rows) {
        doAnswer(inv -> {
            RowCallbackHandler handler = inv.getArgument(1);
            for (var row : rows.entrySet()) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString("filename")).thenReturn(row.getKey());
                when(rs.getLong("chunk_count")).thenReturn(row.getValue());
                handler.processRow(rs);
            }
            return null;
        }).when(jdbcTemplate).query(anyString(), any(RowCallbackHandler.class));
    }

    private CallToolResult callTool(String methodName, Map<String, Object> args) throws Exception {
        var method = args.isEmpty()
                ? EgovDocumentSearchServiceImpl.class.getMethod(methodName)
                : EgovDocumentSearchServiceImpl.class.getMethod(methodName, String.class);
        var callback = new AsyncMcpToolMethodCallback(ReturnMode.TEXT, method, service);
        return callback.apply(null, new CallToolRequest(methodName, args)).block();
    }

    private static String textOf(CallToolResult result) {
        return ((TextContent) result.content().get(0)).text();
    }

    @Test
    @DisplayName("집계 SQL 이 실패하면 describeKnowledgeBase 는 isError 로 응답하고 내부 정보를 싣지 않는다")
    void describeKnowledgeBaseReportsDbFailure() throws Exception {
        aggregationFails();

        CallToolResult result = callTool("describeKnowledgeBase", Map.of());

        assertThat(result.isError()).isTrue();
        assertThat(textOf(result)).contains("지식 베이스 조회 중 오류가 발생했습니다")
                .doesNotContain("10.0.0.5")
                .doesNotContain("인덱싱된 문서가 없습니다");
    }

    @Test
    @DisplayName("집계가 성공하면 파일 목록을 정상 결과로 돌려준다")
    void describeKnowledgeBaseListsFiles() throws Exception {
        aggregationReturns(Map.of("a.md", 3L));

        CallToolResult result = callTool("describeKnowledgeBase", Map.of());

        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(textOf(result)).contains("총 파일 수: 1개").contains("a.md (3 청크)");
    }

    @Test
    @DisplayName("문서가 하나도 없으면 안내 문구를 정상 결과로 돌려준다")
    void emptyIndexIsNormalResult() throws Exception {
        aggregationReturns(Map.of());

        CallToolResult result = callTool("describeKnowledgeBase", Map.of());

        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(textOf(result)).contains("인덱싱된 문서가 없습니다");
    }

    @Test
    @DisplayName("벡터 검색이 실패하면 searchDocuments 는 isError 로 응답하고 내부 정보를 싣지 않는다")
    void searchDocumentsReportsFailure() throws Exception {
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new DataAccessResourceFailureException(INTERNAL_DETAIL));

        CallToolResult result = callTool("searchDocuments", Map.of("query", "공통컴포넌트"));

        assertThat(result.isError()).isTrue();
        assertThat(textOf(result)).contains("문서 검색 중 오류가 발생했습니다").doesNotContain("10.0.0.5");
    }

    @Test
    @DisplayName("집계가 실패하면 자동완성 후보는 빈 목록이다")
    void completionFallsBackToEmpty() {
        aggregationFails();

        assertThat(service.listIndexedFilenames().block()).isEmpty();
    }

    @Test
    @DisplayName("집계가 실패하면 문서 개요 리소스는 청크 수 0 대신 안내 문구로 응답한다")
    void documentSummaryFallsBackToNotice() {
        DocumentMetadata row = new DocumentMetadata();
        row.setFilename("a.md");
        row.setSummary("요약");
        when(repository.findByFilename("a.md")).thenReturn(List.of(row));
        aggregationFails();

        assertThat(service.describeDocument("a.md").block()).isEqualTo("문서 개요 조회 중 오류가 발생했습니다.");
    }
}
