package com.example.webflux.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;

import com.example.webflux.etl.readers.EgovDocxDocumentReader;
import com.example.webflux.etl.readers.EgovHwpDocumentReader;
import com.example.webflux.etl.readers.EgovHwpxDocumentReader;
import com.example.webflux.etl.readers.EgovMarkdownDocumentReader;
import com.example.webflux.etl.readers.EgovPdfDocumentReader;
import com.example.webflux.etl.readers.EgovTxtDocumentReader;
import com.example.webflux.etl.transformers.EgovContentFormatTransformer;
import com.example.webflux.etl.transformers.EgovDocumentChunkTransformer;
import com.example.webflux.etl.transformers.EgovPiiMaskingTransformer;
import com.example.webflux.etl.writers.EgovVectorStoreDocumentWriter;
import com.example.webflux.model.DocumentMetadata;
import com.example.webflux.repository.DocumentMetadataRepository;
import com.example.webflux.service.impl.EgovDocumentManagementServiceImpl;
import com.example.webflux.util.DocumentHashUtil;
import com.example.webflux.util.EgovStaleVectorCleaner;

/** 재인덱싱에서 청크가 만들어지지 않은 파일을 적재된 것으로 기록하지 않는지 확인한다. */
class EgovDocumentManagementNoChunkTest {

    private final EgovTxtDocumentReader txtReader = mock(EgovTxtDocumentReader.class);
    private final EgovPdfDocumentReader pdfReader = mock(EgovPdfDocumentReader.class);
    private final EgovDocumentChunkTransformer chunker = mock(EgovDocumentChunkTransformer.class);
    private final DocumentMetadataRepository repository = mock(DocumentMetadataRepository.class);
    private EgovDocumentManagementServiceImpl service;

    @BeforeEach
    void setUp() {
        EgovContentFormatTransformer formatter = mock(EgovContentFormatTransformer.class);
        when(formatter.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        EgovPiiMaskingTransformer masker = mock(EgovPiiMaskingTransformer.class);
        when(masker.apply(anyList())).thenAnswer(i -> i.getArgument(0));
        when(repository.findByFilenameAndChunkIndex(anyString(), anyInt())).thenReturn(Optional.empty());

        service = new EgovDocumentManagementServiceImpl(
                mock(EgovMarkdownDocumentReader.class), pdfReader, txtReader,
                mock(EgovDocxDocumentReader.class), mock(EgovHwpDocumentReader.class), mock(EgovHwpxDocumentReader.class),
                formatter, masker, chunker, mock(EgovVectorStoreDocumentWriter.class),
                repository, mock(EgovStaleVectorCleaner.class), Runnable::run);
    }

    @Test
    @DisplayName("청크가 없는 파일은 해시를 남기지 않고, 함께 처리한 다른 파일은 남긴다")
    void hashIsSavedOnlyForFilesWithChunks() throws Exception {
        Document longDoc = new Document("긴 본문", Map.of("source", "long.txt"));
        when(txtReader.get()).thenReturn(List.of(longDoc, new Document("짧음", Map.of("source", "short.txt"))));
        when(chunker.apply(anyList())).thenReturn(List.of(longDoc));

        run();

        ArgumentCaptor<DocumentMetadata> saved = ArgumentCaptor.forClass(DocumentMetadata.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getFilename()).isEqualTo("long.txt");
    }

    @Test
    @DisplayName("적재돼 있던 파일이 짧아져 청크가 없으면 예전 해시를 지운다")
    void oldHashIsRemovedWhenFileBecomesTooShort() throws Exception {
        DocumentMetadata old = metadata("a.txt", 0, "예전 본문");
        when(repository.findByFilenameAndChunkIndex("a.txt", 0)).thenReturn(Optional.of(old));
        when(txtReader.get()).thenReturn(List.of(new Document("짧음", Map.of("source", "a.txt"))));
        when(chunker.apply(anyList())).thenReturn(List.of());

        run();

        verify(repository).delete(old);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("바뀌지 않은 페이지가 있는 PDF 는 짧은 페이지도 해시를 남겨 매번 다시 처리하지 않는다")
    void shortPageOfIndexedPdfKeepsHash() throws Exception {
        when(repository.findByFilenameAndChunkIndex("a.pdf", 0))
                .thenReturn(Optional.of(metadata("a.pdf", 0, "첫 페이지")));
        when(pdfReader.get()).thenReturn(List.of(
                new Document("첫 페이지", Map.of("source", "a.pdf", "page_number", 1)),
                new Document("끝", Map.of("source", "a.pdf", "page_number", 2))));
        when(chunker.apply(anyList())).thenReturn(List.of());

        run();

        ArgumentCaptor<DocumentMetadata> saved = ArgumentCaptor.forClass(DocumentMetadata.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getChunkIndex()).isEqualTo(1);
        verify(repository, never()).delete(any());
    }

    private void run() throws Exception {
        service.loadDocumentsAsync().get(5, TimeUnit.SECONDS);
    }

    private static DocumentMetadata metadata(String filename, int chunkIndex, String text) {
        return new DocumentMetadata(null, filename, chunkIndex,
                DocumentHashUtil.calculateHash(text), LocalDateTime.now(), null, null);
    }
}
