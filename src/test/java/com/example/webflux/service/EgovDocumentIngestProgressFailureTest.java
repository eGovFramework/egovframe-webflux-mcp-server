package com.example.webflux.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springaicommunity.mcp.context.McpAsyncRequestContext;
import org.springaicommunity.mcp.context.McpRequestContextTypes.ProgressSpec;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.example.webflux.etl.transformers.EgovContentFormatTransformer;
import com.example.webflux.etl.transformers.EgovDocumentChunkTransformer;
import com.example.webflux.etl.transformers.EgovPiiMaskingTransformer;
import com.example.webflux.model.DocumentMetadata;
import com.example.webflux.repository.DocumentMetadataRepository;
import com.example.webflux.service.impl.EgovDocumentIngestServiceImpl;
import com.example.webflux.util.EgovStaleVectorCleaner;

import reactor.core.publisher.Mono;

/**
 * 회귀 테스트: DB 저장(트랜잭션 커밋)이 끝난 뒤 보내는 마지막 진행률 알림(4/4 "임베딩 완료")이
 * 실패해도 적재는 성공으로 완료되어야 한다.
 *
 * 배경: 예전 코드는 runPipeline의 마지막 단계가
 *   ctx.progress(spec -> ... .message("임베딩 완료 ...")).thenReturn(buildReturnMessage(...))
 * 이어서 진행률 알림 Mono 가 에러를 내면(예: 클라이언트 SSE 중계 실패) 저장·교체 성공 이후에도
 * onErrorMap 을 타고 DocumentIngestFailedException("적재 중 오류가 발생했습니다")으로 끝나,
 * 클라이언트에는 데이터가 저장됐는데 실패로 전달되는 문제가 있었다.
 * 마지막 알림 실패는 ErrorEnvelope 로 감싸 onErrorResume 이 표준 성공 결과를 반환하도록
 * 격리했다. 알림 실패는 실제 MCP 서버처럼 에러 Mono 로 전달된다고 가정한다.
 */
class EgovDocumentIngestProgressFailureTest {

    private static final String PAGE = "The first page contains enough text to create an embedding and pass extraction.";
    private static final String UPDATED_PAGE = "The updated page contains enough text to create a new embedding and pass extraction.";
    private static final String JOB_ID = "job-repro";
    private static final String FILENAME = "repro.txt";

    private final EgovDocumentChunkTransformer chunker = mock(EgovDocumentChunkTransformer.class);
    private final PgVectorStore vectorStore = mock(PgVectorStore.class);
    private final DocumentMetadataRepository repository = mock(DocumentMetadataRepository.class);
    private final EgovStaleVectorCleaner cleaner = mock(EgovStaleVectorCleaner.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final SimpleTransactionStatus transaction = new SimpleTransactionStatus();
    private EgovDocumentIngestServiceImpl service;

    @BeforeEach
    void setUp() {
        EgovContentFormatTransformer formatter = mock(EgovContentFormatTransformer.class);
        when(formatter.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        EgovPiiMaskingTransformer masker = mock(EgovPiiMaskingTransformer.class);
        when(masker.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        when(transactions.getTransaction(any())).thenReturn(transaction);

        service = new EgovDocumentIngestServiceImpl(formatter, masker, chunker, vectorStore, repository, cleaner,
                transactions);
    }

    @Test
    @DisplayName("커밋 완료 후 마지막(4/4) 진행률 알림이 실패해도 적재는 성공으로 완료된다")
    void lastProgressFailureAfterCommitDoesNotFailIngest() {
        // 첫 successful 적재로 해시를 인덱싱해 두고, 두 번째 적재는 본문만 변경한다.
        indexOnce();

        // 진행률 알림이 마지막(4/4)에서만 실패하는 컨텍스트.
        McpAsyncRequestContext failingCtx = contextFailingLastProgress();

        String result = ingest(failingCtx, UPDATED_PAGE);

        // 알림 실패가 적재 결과에 영향을 주지 않는다: 저장은 커밋되고 성공이 반환된다.
        assertThat(result).contains("임베딩 완료 - 1개 청크가 RAG 지식 베이스에 추가되었습니다");
        verify(transactions).commit(transaction);
        verify(vectorStore).add(anyList());
        verify(repository).save(any(DocumentMetadata.class));
    }

    @Test
    @DisplayName("대조: 같은 변경 적재에서 진행률 알림이 성공하면 성공 메시지가 반환된다")
    void successfulProgressCompletesIngest() {
        indexOnce();

        String result = ingest(IngestTestSupport.context(), UPDATED_PAGE);

        assertThat(result).contains("임베딩 완료 - 1개 청크가 RAG 지식 베이스에 추가되었습니다");
        verify(transactions).commit(transaction);
    }

    // 진행률 알림만 실패하는 MCP 컨텍스트. 저장 경로는 실제 트랜잭션(mock TM)으로 그대로 태운다.
    // 실패는 setter 실행 중 동기 예외가 아니라 "알림 전송 Mono 에러"로 내야 실제 서버와
    // 같다(전용 클라이언트 SSE 중계는 전송 실패를 반환 Mono 의 에러로 알림).
    private McpAsyncRequestContext contextFailingLastProgress() {
        McpAsyncRequestContext ctx = mock(McpAsyncRequestContext.class);
        when(ctx.progress(any(Consumer.class))).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<ProgressSpec> setter = invocation.getArgument(0);
            FailingProgressSpec spec = new FailingProgressSpec();
            setter.accept(spec);
            return spec.notification;
        });
        when(ctx.sampleEnabled()).thenReturn(Mono.just(false));
        return ctx;
    }

    /**
     * 마지막(4/4) "임베딩 완료" 알림의 전송 실패를 재현하는 ProgressSpec.
     * 해당 알림의 전송 Mono 를 에러로 바꿔 두고, 앞선 1/4~3/4 알림은 통과
     * (알림 성공 Mono)로 남긴다. 실제 MCP 서버처럼 실패는 반환 Mono 의 에러로 온다.
     */
    private static final class FailingProgressSpec implements ProgressSpec {
        private Mono<Void> notification = Mono.empty();

        @Override
        public ProgressSpec progress(double progress) {
            return this;
        }

        @Override
        public ProgressSpec total(double total) {
            return this;
        }

        @Override
        public ProgressSpec meta(java.util.Map<String, Object> meta) {
            return this;
        }

        @Override
        public ProgressSpec meta(String key, Object value) {
            return this;
        }

        @Override
        public ProgressSpec message(String text) {
            if (text != null && text.startsWith("임베딩 완료")) {
                notification = Mono.error(new IllegalStateException(
                        "progress notification failed: " + text));
            }
            return this;
        }
    }

    // PDF 리더가 실제로 추출한 본문으로 저장한 해시를 인덱싱해 두어, 재현 적재가
    // "변경 페이지 1개" 경로를 타게 한다(기존 테스트의 indexPdf와 같은 기법).
    private void indexOnce() {
        when(chunker.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        ingest(IngestTestSupport.context(), PAGE);

        ArgumentCaptor<DocumentMetadata> saved = ArgumentCaptor.forClass(DocumentMetadata.class);
        verify(repository).save(saved.capture());
        when(repository.findByFilename(FILENAME)).thenReturn(List.of(saved.getValue()));
        clearInvocations(repository, cleaner, vectorStore, chunker, transactions);
    }

    private String ingest(McpAsyncRequestContext ctx, String content) {
        return service.ingestDocument(ctx, JOB_ID, FILENAME, content, "text/plain").block();
    }
}
