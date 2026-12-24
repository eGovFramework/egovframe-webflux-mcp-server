package com.example.webflux.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springaicommunity.mcp.context.McpAsyncRequestContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;

import com.example.webflux.etl.transformers.EgovContentFormatTransformer;
import com.example.webflux.etl.transformers.EgovDocumentChunkTransformer;
import com.example.webflux.etl.transformers.EgovPiiMaskingTransformer;
import com.example.webflux.repository.DocumentMetadataRepository;
import com.example.webflux.service.impl.EgovDocumentIngestServiceImpl;
import com.example.webflux.util.DocumentIngestFailedException;
import com.example.webflux.util.EgovStaleVectorCleaner;

import reactor.core.publisher.Mono;

/** 임베딩할 본문이 없는 문서를 적재 성공으로 알리지 않는지 확인한다. */
class EgovDocumentIngestNoContentTest {

    private final EgovDocumentChunkTransformer chunker = mock(EgovDocumentChunkTransformer.class);
    private final PgVectorStore vectorStore = mock(PgVectorStore.class);
    private final DocumentMetadataRepository repository = mock(DocumentMetadataRepository.class);
    private final EgovStaleVectorCleaner cleaner = mock(EgovStaleVectorCleaner.class);
    private final McpAsyncRequestContext ctx = mock(McpAsyncRequestContext.class);
    private EgovDocumentIngestServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EgovContentFormatTransformer formatter = mock(EgovContentFormatTransformer.class);
        when(formatter.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        EgovPiiMaskingTransformer masker = mock(EgovPiiMaskingTransformer.class);
        when(masker.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        when(repository.findByFilenameAndChunkIndex(anyString(), anyInt())).thenReturn(Optional.empty());
        when(ctx.progress(any(Consumer.class))).thenReturn(Mono.empty());
        when(ctx.sampleEnabled()).thenReturn(Mono.just(false));

        service = new EgovDocumentIngestServiceImpl(formatter, masker, chunker, vectorStore, repository, cleaner);
    }

    @Test
    @DisplayName("청크가 없으면 실패로 끝내고 기존 벡터와 해시를 건드리지 않는다")
    void failsWithoutTouchingExistingData() {
        when(chunker.apply(anyList())).thenReturn(List.of());

        assertThatThrownBy(() -> ingest("짧은 문서"))
                .isInstanceOf(DocumentIngestFailedException.class)
                .hasMessageContaining("적재가 거부되었습니다")
                .hasMessageContaining("임베딩할 수 있는 본문이 없습니다");

        verify(cleaner, never()).deleteBySource(anyString());
        verify(vectorStore, never()).add(anyList());
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("추출된 텍스트가 없으면 '변경 없음'이 아니라 실패로 끝낸다")
    void failsWhenNoTextIsExtracted() {
        assertThatThrownBy(() -> ingest("  \n "))
                .isInstanceOf(DocumentIngestFailedException.class)
                .hasMessageContaining("추출된 텍스트가 없습니다");
    }

    @Test
    @DisplayName("청크가 있으면 이전과 같이 적재하고 성공 메시지를 돌려준다")
    void succeedsWithChunks() {
        when(chunker.apply(anyList())).thenReturn(List.of(new Document("본문", Map.of("source", "a.txt"))));

        assertThat(ingest("충분히 긴 본문")).contains("임베딩 완료 - 1개 청크");

        verify(vectorStore).add(anyList());
        verify(repository).save(any());
    }

    private String ingest(String content) {
        return service.ingestDocument(ctx, "job-1", "a.txt", content, "text/plain").block();
    }
}
