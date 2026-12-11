package com.ragmcp.studio.application;

import com.ragmcp.studio.adapter.out.document.FilesystemDocumentExtractor;
import com.ragmcp.studio.adapter.out.sqlite.SqliteVectorStoreAdapter;
import com.ragmcp.studio.domain.model.DocumentUpsertResult;
import com.ragmcp.studio.domain.model.EmbeddingModelInfo;
import com.ragmcp.studio.domain.model.IngestionConfig;
import com.ragmcp.studio.domain.model.IngestionProgress;
import com.ragmcp.studio.domain.port.EmbeddingPort;
import com.ragmcp.studio.domain.service.DocumentChunker;
import com.ragmcp.studio.domain.service.RrfFusion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IngestionServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void incrementalSyncSkipsUnchangedReindexesModifiedAndRemovesDeletedFiles() throws Exception {
        Path docsDir = tempDir.resolve("docs");
        Files.createDirectories(docsDir);
        Files.writeString(docsDir.resolve("a.md"), "# Doc A\nStable content alpha.");
        Files.writeString(docsDir.resolve("b.md"), "# Doc B\nInitial content beta.");

        Path dbFile = tempDir.resolve("rag.db");
        CountingStubEmbeddingPort embeddingPort = new CountingStubEmbeddingPort();
        SqliteVectorStoreAdapter store = new SqliteVectorStoreAdapter();

        try (IngestionService service = new IngestionService(
                new FilesystemDocumentExtractor(),
                new DocumentChunker(),
                embeddingPort,
                store
        )) {
            // 1. Full ingestion
            service.startIngestion(new IngestionConfig(docsDir.toString(), dbFile.toString(), 500, 50, "stub-b", false));
            IngestionProgress first = waitForCompletion(service);
            assertThat(first).isInstanceOf(IngestionProgress.Completed.class);
            assertThat(embeddingPort.embedCalls.get()).isEqualTo(2);
            assertThat(store.readMetadata(dbFile.toString()).embedModel()).isEqualTo("stub-b");

            // 2. Modify b.md, add c.md, delete a.md
            Files.delete(docsDir.resolve("a.md"));
            Files.writeString(docsDir.resolve("b.md"), "# Doc B\nUpdated content beta v2.");
            Files.writeString(docsDir.resolve("c.md"), "# Doc C\nBrand new gamma.");

            // Keep an unchanged file d.md? Let's test unchanged on a second sync right after
            embeddingPort.embedCalls.set(0);
            service.startIngestion(new IngestionConfig(docsDir.toString(), dbFile.toString(), 500, 50, "stub-b", true));
            IngestionProgress second = waitForCompletion(service);
            assertThat(second).isInstanceOf(IngestionProgress.Completed.class);
            assertThat(embeddingPort.embedCalls.get()).isEqualTo(2); // b.md + c.md

            Map<String, String> hashes = service.listDocumentHashes(dbFile.toString());
            assertThat(hashes).containsOnlyKeys("b.md", "c.md");

            // 3. Third sync with no changes -> 0 embeddings computed!
            embeddingPort.embedCalls.set(0);
            service.startIngestion(new IngestionConfig(docsDir.toString(), dbFile.toString(), 500, 50, null, true));
            IngestionProgress third = waitForCompletion(service);
            assertThat(third).isInstanceOf(IngestionProgress.Completed.class);
            assertThat(embeddingPort.embedCalls.get()).isEqualTo(0);

            // 4. Attempting incremental sync with a different model fails cleanly
            service.startIngestion(new IngestionConfig(docsDir.toString(), dbFile.toString(), 500, 50, "stub-a", true));
            IngestionProgress mismatch = waitForCompletion(service);
            assertThat(mismatch).isInstanceOf(IngestionProgress.Failed.class);
            assertThat(((IngestionProgress.Failed) mismatch).error()).contains("cannot incrementally update");
        }
    }

    @Test
    void unitUpsertAndDeleteWorkWithoutFullRebuild() {
        Path dbFile = tempDir.resolve("unit.db");
        CountingStubEmbeddingPort embeddingPort = new CountingStubEmbeddingPort();
        SqliteVectorStoreAdapter store = new SqliteVectorStoreAdapter();
        SearchService searchService = new SearchService(embeddingPort, store, new RrfFusion());

        try (IngestionService service = new IngestionService(
                new FilesystemDocumentExtractor(),
                new DocumentChunker(),
                embeddingPort,
                store
        )) {
            DocumentUpsertResult created = service.upsertDocument(
                    dbFile.toString(),
                    "sharepoint/policy.md",
                    "Policy",
                    "# Security\nPasswords must be rotated.",
                    null,
                    500,
                    50,
                    "stub-b"
            );
            assertThat(created.skipped()).isFalse();
            assertThat(created.chunkCount()).isEqualTo(1);
            assertThat(created.embedModel()).isEqualTo("stub-b");

            // Upserting same content again skips re-embedding
            embeddingPort.embedCalls.set(0);
            DocumentUpsertResult skipped = service.upsertDocument(
                    dbFile.toString(),
                    "sharepoint/policy.md",
                    "Policy",
                    "# Security\nPasswords must be rotated.",
                    null,
                    500,
                    50,
                    null
            );
            assertThat(skipped.skipped()).isTrue();
            assertThat(embeddingPort.embedCalls.get()).isEqualTo(0);

            // SearchService resolves stub-b automatically from DB metadata
            assertThat(searchService.search(dbFile.toString(), "passwords rotated", 5))
                    .extracting(r -> r.source())
                    .containsExactly("sharepoint/policy.md");

            // Model mismatch rejected
            assertThatThrownBy(() -> service.upsertDocument(
                    dbFile.toString(),
                    "sharepoint/policy.md",
                    "Policy",
                    "# Security\nNew content",
                    null,
                    500,
                    50,
                    "stub-a"
            )).isInstanceOf(IllegalStateException.class);

            // Delete removes document
            assertThat(service.deleteDocument(dbFile.toString(), "sharepoint/policy.md")).isTrue();
            assertThat(service.listDocumentHashes(dbFile.toString())).isEmpty();
        }
    }

    private static IngestionProgress waitForCompletion(IngestionService service) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (service.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        return service.getProgress();
    }

    private static final class CountingStubEmbeddingPort implements EmbeddingPort {
        final AtomicInteger embedCalls = new AtomicInteger();

        private final List<EmbeddingModelInfo> models = List.of(
                new EmbeddingModelInfo("stub-a", "Stub A", 3, 512, "1 MB", "EN", "Asymmetric", "A", "A", "A", true),
                new EmbeddingModelInfo("stub-b", "Stub B", 3, 512, "1 MB", "EN", "Symmetric", "B", "B", "B", false)
        );

        @Override
        public String modelName() {
            return "stub-a";
        }

        @Override
        public int dimensions() {
            return 3;
        }

        @Override
        public List<EmbeddingModelInfo> availableModels() {
            return models;
        }

        @Override
        public float[] embedDocument(String text) {
            return embedDocument(modelName(), text);
        }

        @Override
        public float[] embedQuery(String text) {
            return embedQuery(modelName(), text);
        }

        @Override
        public float[] embedDocument(String modelId, String text) {
            modelInfo(modelId);
            embedCalls.incrementAndGet();
            return new float[]{1.0f, 0.0f, 0.0f};
        }

        @Override
        public float[] embedQuery(String modelId, String text) {
            modelInfo(modelId);
            return new float[]{1.0f, 0.0f, 0.0f};
        }
    }
}
