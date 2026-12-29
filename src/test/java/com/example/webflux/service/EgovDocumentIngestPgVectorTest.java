package com.example.webflux.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springaicommunity.mcp.context.McpAsyncRequestContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.example.webflux.config.EgovCommonConfig;
import com.example.webflux.etl.transformers.EgovContentFormatTransformer;
import com.example.webflux.etl.transformers.EgovDocumentChunkTransformer;
import com.example.webflux.etl.transformers.EgovPiiMaskingTransformer;
import com.example.webflux.model.DocumentMetadata;
import com.example.webflux.repository.DocumentMetadataRepository;
import com.example.webflux.service.impl.EgovDocumentIngestServiceImpl;
import com.example.webflux.util.DocumentIngestFailedException;
import com.example.webflux.util.EgovStaleVectorCleaner;
import com.example.webflux.util.NoEmbeddableContentException;

/** 전용 pgvector 테스트 DB 만 사용한다. 테스트 자체에 트랜잭션을 걸지 않고 커밋된 상태를 다시 읽는다. */
@EnabledIfEnvironmentVariable(named = "PGVECTOR_TEST_URL", matches = ".+")
@SpringJUnitConfig(EgovDocumentIngestPgVectorTest.Config.class)
@DirtiesContext
class EgovDocumentIngestPgVectorTest {

    private static final String SCHEMA = "ingest_" + UUID.randomUUID().toString().replace("-", "");
    private static final String VECTORS = SCHEMA + ".vector_store";
    private static final String METADATA = SCHEMA + ".document_metadata";
    private static final String FIRST = "The original first page contains enough text to create an embedding.";
    private static final String THIRD = "The original third page contains enough text to create an embedding.";
    private static final String UPDATED = "The updated first page contains enough text to create an embedding.";
    private static final String UPDATED_THIRD = "The updated third page contains enough text to create an embedding.";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
        registry.add("spring.ai.vectorstore.pgvector.table-name", () -> VECTORS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ImportAutoConfiguration(HibernateJpaAutoConfiguration.class)
    @EntityScan(basePackageClasses = DocumentMetadata.class)
    @EnableJpaRepositories(basePackageClasses = DocumentMetadataRepository.class)
    @EnableTransactionManagement
    @Import({ EgovCommonConfig.class, EgovDocumentIngestServiceImpl.class, EgovStaleVectorCleaner.class,
            EgovDocumentChunkTransformer.class, EgovContentFormatTransformer.class, EgovPiiMaskingTransformer.class })
    static class Config {
        @Bean
        DataSource dataSource() {
            DataSource source = new DriverManagerDataSource(System.getenv("PGVECTOR_TEST_URL"),
                    System.getenv("PGVECTOR_TEST_USER"), System.getenv("PGVECTOR_TEST_PASSWORD"));
            new JdbcTemplate(source).execute("CREATE SCHEMA " + SCHEMA);
            return source;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource source) {
            return new JdbcTemplate(source);
        }

        @Bean
        PgVectorStore vectorStore(JdbcTemplate jdbc) {
            // 한 쪽씩 별도 INSERT 를 실행해 두 번째 INSERT 실패 전에 첫 번째 쓰기가 끝나게 한다.
            return PgVectorStore.builder(jdbc, new LocalEmbeddings()).schemaName(SCHEMA)
                    .dimensions(3).initializeSchema(true).indexType(PgVectorStore.PgIndexType.NONE)
                    .maxDocumentBatchSize(1).build();
        }
    }

    private static class LocalEmbeddings implements EmbeddingModel {
        @Override
        public float[] embed(Document document) {
            return embed(document.getText());
        }

        @Override
        public float[] embed(String text) {
            return new float[] { 1, text.length(), text.hashCode() % 997 };
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<Embedding> embeddings = new ArrayList<>();
            for (String text : request.getInstructions()) {
                embeddings.add(new Embedding(embed(text), embeddings.size()));
            }
            return new EmbeddingResponse(embeddings);
        }
    }

    @AfterAll
    static void dropSchema(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
    }

    @Autowired private EgovDocumentIngestService service;
    @Autowired private JdbcTemplate jdbc;
    private final McpAsyncRequestContext ctx = IngestTestSupport.context();
    private String filename;
    private Snapshot before;

    @BeforeEach
    void seed(TestInfo test) throws IOException {
        filename = test.getTestMethod().orElseThrow().getName() + ".pdf";
        ingest(FIRST, "The second page will become a blank page after the new upload.", THIRD,
                "The fourth page will be removed from the end of the document.");
        before = snapshot();
        assertThat(before.vectors()).hasSize(4);
        assertThat(before.metadata()).hasSize(4);
    }

    @Test
    void rollsBackPartialVectorInsert() {
        // 두 번째 INSERT 시점에 실제로 새 첫 쪽이 보일 때만 실패시킨다.
        jdbc.execute("""
                CREATE FUNCTION %1$s.fail_second_vector() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.metadata->>'source' = '%3$s' AND NEW.metadata->>'page_number' = '3' AND EXISTS (
                        SELECT FROM %2$s WHERE metadata->>'source' = NEW.metadata->>'source'
                        AND metadata->>'page_number' = '1' AND content LIKE '%%updated%%'
                    ) THEN RAISE EXCEPTION 'partial vector insert'; END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fail_second_vector BEFORE INSERT ON %2$s
                FOR EACH ROW EXECUTE FUNCTION %1$s.fail_second_vector()
                """.formatted(SCHEMA, VECTORS, filename));

        assertThatThrownBy(() -> ingest(UPDATED, "", UPDATED_THIRD))
                .isInstanceOf(DocumentIngestFailedException.class).hasStackTraceContaining("partial vector insert");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void rollsBackMetadataUpdateAndNewVectors() {
        jdbc.execute("""
                CREATE FUNCTION %1$s.fail_hash_update() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.filename = '%2$s' AND NEW.content_hash <> OLD.content_hash AND EXISTS (
                        SELECT FROM %3$s WHERE metadata->>'source' = NEW.filename AND content LIKE '%%updated%%'
                    ) THEN RAISE EXCEPTION 'metadata update failed'; END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fail_hash_update AFTER UPDATE ON %4$s
                FOR EACH ROW EXECUTE FUNCTION %1$s.fail_hash_update()
                """.formatted(SCHEMA, filename, VECTORS, METADATA));

        assertThatThrownBy(() -> ingest(UPDATED, "", THIRD))
                .isInstanceOf(DocumentIngestFailedException.class).hasStackTraceContaining("metadata update failed");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void rejectsEmptyReplacementBeforeRemovingPages() {
        assertThatThrownBy(() -> ingest("Too short.", ""))
                .isInstanceOf(DocumentIngestFailedException.class).hasCauseInstanceOf(NoEmbeddableContentException.class);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void removesBlankMiddleAndTailWithoutReembedding() throws IOException {
        assertThat(ingest(FIRST, "", THIRD)).contains("임베딩을 생략합니다");
        Snapshot after = snapshot();
        assertThat(after.vectors()).containsExactly(before.vectors().get(0), before.vectors().get(2));
        assertThat(after.metadata()).containsExactly(before.metadata().get(0), before.metadata().get(2));
    }

    @Test
    void replacesOnlyChangedPagesAndRemovesMissingPages() throws IOException {
        assertThat(ingest(UPDATED, "", THIRD)).contains("임베딩 완료 - 1개 청크");
        Snapshot after = snapshot();
        assertThat(after.vectors()).hasSize(2);
        assertThat(after.vectors().get(0).replaceAll("\\s+", " ")).contains(UPDATED).doesNotContain(FIRST);
        assertThat(after.vectors().get(1)).isEqualTo(before.vectors().get(2));
        assertThat(after.metadata()).hasSize(2);
        assertThat(after.metadata().get(1)).isEqualTo(before.metadata().get(2));
        assertThat(ingest(UPDATED, "", THIRD)).contains("임베딩을 생략합니다");
        assertThat(snapshot()).isEqualTo(after);
    }

    private String ingest(String... pages) throws IOException {
        return service.ingestDocument(ctx, "job-1", filename, IngestTestSupport.pdf(pages), "application/pdf").block();
    }

    private record Snapshot(List<String> vectors, List<String> metadata) {}

    private Snapshot snapshot() {
        return new Snapshot(
                jdbc.queryForList("SELECT row_to_json(v)::text FROM " + VECTORS
                        + " v WHERE metadata->>'source' = ? ORDER BY (metadata->>'page_number')::int", String.class, filename),
                jdbc.queryForList("SELECT row_to_json(m)::text FROM " + METADATA
                        + " m WHERE filename = ? ORDER BY chunk_index", String.class, filename));
    }
}
