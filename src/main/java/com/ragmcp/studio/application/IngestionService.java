package com.ragmcp.studio.application;

import com.ragmcp.studio.domain.model.Chunk;
import com.ragmcp.studio.domain.model.DatabaseMetadata;
import com.ragmcp.studio.domain.model.DocumentContent;
import com.ragmcp.studio.domain.model.DocumentUpsertResult;
import com.ragmcp.studio.domain.model.EmbeddingModelInfo;
import com.ragmcp.studio.domain.model.IngestionConfig;
import com.ragmcp.studio.domain.model.IngestionProgress;
import com.ragmcp.studio.domain.port.DocumentExtractorPort;
import com.ragmcp.studio.domain.port.EmbeddingPort;
import com.ragmcp.studio.domain.port.VectorStorePort;
import com.ragmcp.studio.domain.service.ContentHash;
import com.ragmcp.studio.domain.service.DocumentChunker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public class IngestionService implements AutoCloseable {

    private static final int MAX_LOG_ENTRIES = 500;
    private static final DateTimeFormatter LOG_TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);

    private final DocumentExtractorPort documentExtractor;
    private final DocumentChunker documentChunker;
    private final EmbeddingPort embeddingPort;
    private final VectorStorePort vectorStore;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicReference<IngestionProgress> progress = new AtomicReference<>(new IngestionProgress.Idle());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<Consumer<IngestionProgress>> listeners = new CopyOnWriteArrayList<>();

    public IngestionService(
            DocumentExtractorPort documentExtractor,
            DocumentChunker documentChunker,
            EmbeddingPort embeddingPort,
            VectorStorePort vectorStore
    ) {
        this.documentExtractor = Objects.requireNonNull(documentExtractor, "documentExtractor must not be null");
        this.documentChunker = Objects.requireNonNull(documentChunker, "documentChunker must not be null");
        this.embeddingPort = Objects.requireNonNull(embeddingPort, "embeddingPort must not be null");
        this.vectorStore = Objects.requireNonNull(vectorStore, "vectorStore must not be null");
    }

    public IngestionProgress startIngestion(IngestionConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("An ingestion job is already running");
        }

        cancelRequested.set(false);
        List<String> initialLogs = new ArrayList<>();
        String modeLabel = config.incremental() ? "incremental sync" : "full ingestion";
        appendLog(initialLogs, "Starting " + modeLabel + " from " + config.sourceDir() + " -> " + config.dbPath());

        IngestionProgress initial = new IngestionProgress.Running(0, 0, 0, "", initialLogs);
        publish(initial);

        executor.submit(() -> executeIngestion(config, initialLogs));
        return initial;
    }

    public DocumentUpsertResult upsertDocument(
            String dbPath,
            String source,
            String title,
            String content,
            String contentHash,
            Integer chunkSize,
            Integer chunkOverlap,
            String requestedModel
    ) {
        if (dbPath == null || dbPath.isBlank()) {
            throw new IllegalArgumentException("dbPath must not be blank");
        }
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("source must not be blank");
        }
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        if (running.get()) {
            throw new IllegalStateException("Cannot upsert a document while a batch ingestion job is running");
        }

        String cleanDbPath = dbPath.trim();
        String cleanSource = source.trim();
        String cleanTitle = (title == null || title.isBlank()) ? cleanSource : title.trim();
        int effectiveChunkSize = chunkSize != null ? chunkSize : IngestionConfig.DEFAULT_CHUNK_SIZE;
        int effectiveChunkOverlap = chunkOverlap != null ? chunkOverlap : IngestionConfig.DEFAULT_CHUNK_OVERLAP;
        String effectiveHash = (contentHash == null || contentHash.isBlank())
                ? ContentHash.sha256(content)
                : contentHash.trim();

        String activeModel;
        if (!vectorStore.databaseExists(cleanDbPath)) {
            EmbeddingModelInfo modelInfo = embeddingPort.modelInfo(requestedModel);
            activeModel = modelInfo.id();
            vectorStore.initializeDatabase(cleanDbPath, activeModel, modelInfo.dimensions());
        } else {
            DatabaseMetadata metadata = vectorStore.readMetadata(cleanDbPath);
            activeModel = resolveAndValidateExistingModel(metadata, requestedModel);
            Map<String, String> existingHashes = vectorStore.listDocumentHashes(cleanDbPath);
            if (effectiveHash.equals(existingHashes.get(cleanSource))) {
                int existingCount = vectorStore.listIndexedSources(cleanDbPath).stream()
                        .filter(s -> s.source().equals(cleanSource))
                        .mapToInt(s -> (int) s.chunkCount())
                        .findFirst()
                        .orElse(0);
                return new DocumentUpsertResult(cleanDbPath, cleanSource, effectiveHash, existingCount, activeModel, true);
            }
        }

        DocumentContent document = new DocumentContent(cleanSource, cleanTitle, content);
        List<Chunk> chunks = documentChunker.chunk(document, effectiveChunkSize, effectiveChunkOverlap);

        List<Chunk> embeddedChunks = new ArrayList<>(chunks.size());
        for (Chunk chunk : chunks) {
            float[] vector = embeddingPort.embedDocument(activeModel, chunk.content());
            embeddedChunks.add(chunk.withEmbedding(vector));
        }

        vectorStore.replaceDocumentChunks(cleanDbPath, cleanSource, effectiveHash, embeddedChunks);
        return new DocumentUpsertResult(cleanDbPath, cleanSource, effectiveHash, embeddedChunks.size(), activeModel, false);
    }

    public boolean deleteDocument(String dbPath, String source) {
        if (dbPath == null || dbPath.isBlank()) {
            throw new IllegalArgumentException("dbPath must not be blank");
        }
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("source must not be blank");
        }
        if (running.get()) {
            throw new IllegalStateException("Cannot delete a document while a batch ingestion job is running");
        }
        return vectorStore.deleteDocument(dbPath.trim(), source.trim());
    }

    public Map<String, String> listDocumentHashes(String dbPath) {
        if (dbPath == null || dbPath.isBlank()) {
            throw new IllegalArgumentException("dbPath must not be blank");
        }
        return vectorStore.listDocumentHashes(dbPath.trim());
    }

    public void cancel() {
        cancelRequested.set(true);
    }

    public boolean isRunning() {
        return running.get();
    }

    public IngestionProgress getProgress() {
        return progress.get();
    }

    public AutoCloseable addProgressListener(Consumer<IngestionProgress> listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    public void removeProgressListener(Consumer<IngestionProgress> listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    private void executeIngestion(IngestionConfig config, List<String> logs) {
        long startNanos = System.nanoTime();
        int processedFiles = 0;
        int totalFiles = 0;
        int totalChunks = 0;
        int updatedFiles = 0;
        int skippedUnchanged = 0;
        int deletedFiles = 0;

        try {
            Path rootDir = Path.of(config.sourceDir());
            if (!Files.exists(rootDir) || !Files.isDirectory(rootDir)) {
                throw new IllegalArgumentException("Source directory does not exist or is not a directory: " + rootDir);
            }

            List<Path> files = documentExtractor.listSupportedFiles(rootDir);
            totalFiles = files.size();
            appendLog(logs, "Discovered " + totalFiles + " supported file(s)");
            publish(new IngestionProgress.Running(0, totalFiles, 0, "", logs));

            if (cancelRequested.get()) {
                appendLog(logs, "Ingestion cancelled before embedding probe");
                publish(new IngestionProgress.Cancelled(0, totalFiles, logs));
                return;
            }

            boolean incrementalSync = config.incremental() && vectorStore.databaseExists(config.dbPath());
            String embedModel;
            int dimensions;
            Map<String, String> existingHashes;

            if (incrementalSync) {
                DatabaseMetadata metadata = vectorStore.readMetadata(config.dbPath());
                embedModel = resolveAndValidateExistingModel(metadata, config.embedModel());
                dimensions = embeddingPort.modelInfo(embedModel).dimensions();
                existingHashes = vectorStore.listDocumentHashes(config.dbPath());
                appendLog(logs, "Incremental sync on existing database using model '" + embedModel
                        + "' (" + dimensions + " dimensions, " + existingHashes.size() + " tracked document(s))");
            } else {
                EmbeddingModelInfo modelInfo = embeddingPort.modelInfo(config.embedModel());
                embedModel = modelInfo.id();
                dimensions = modelInfo.dimensions();
                existingHashes = Map.of();
                appendLog(logs, "Using embedded ONNX model '" + embedModel + "' (" + dimensions + " dimensions)");
                vectorStore.initializeDatabase(config.dbPath(), embedModel, dimensions);
                appendLog(logs, "Initialized SQLite vector store at " + config.dbPath());
            }

            publish(new IngestionProgress.Running(0, totalFiles, 0, "", logs));

            Set<String> seenSources = new HashSet<>();

            for (Path file : files) {
                if (cancelRequested.get()) {
                    vectorStore.evictCache(config.dbPath());
                    appendLog(logs, "Ingestion cancelled after " + processedFiles + "/" + totalFiles + " file(s)");
                    publish(new IngestionProgress.Cancelled(processedFiles, totalFiles, logs));
                    return;
                }

                String displayPath = relativizeSafe(rootDir, file);
                seenSources.add(displayPath);
                publish(new IngestionProgress.Running(processedFiles, totalFiles, totalChunks, displayPath, logs));

                try {
                    DocumentContent document = documentExtractor.extract(rootDir, file);
                    String hash = ContentHash.sha256(document.content());

                    if (incrementalSync && hash.equals(existingHashes.get(document.source()))) {
                        skippedUnchanged++;
                        processedFiles++;
                        appendLog(logs, "Unchanged (skipped): " + displayPath);
                        publish(new IngestionProgress.Running(processedFiles, totalFiles, totalChunks, displayPath, logs));
                        continue;
                    }

                    List<Chunk> chunks = documentChunker.chunk(document, config.chunkSize(), config.chunkOverlap());

                    if (chunks.isEmpty()) {
                        if (incrementalSync && existingHashes.containsKey(document.source())) {
                            vectorStore.deleteDocument(config.dbPath(), document.source());
                            deletedFiles++;
                        }
                        appendLog(logs, "Skipped empty file: " + displayPath);
                        processedFiles++;
                        publish(new IngestionProgress.Running(processedFiles, totalFiles, totalChunks, displayPath, logs));
                        continue;
                    }

                    List<Chunk> embeddedChunks = new ArrayList<>(chunks.size());
                    for (Chunk chunk : chunks) {
                        if (cancelRequested.get()) {
                            vectorStore.evictCache(config.dbPath());
                            appendLog(logs, "Ingestion cancelled during file: " + displayPath);
                            publish(new IngestionProgress.Cancelled(processedFiles, totalFiles, logs));
                            return;
                        }
                        float[] vector = embeddingPort.embedDocument(embedModel, chunk.content());
                        embeddedChunks.add(chunk.withEmbedding(vector));
                    }

                    vectorStore.replaceDocumentChunks(config.dbPath(), document.source(), hash, embeddedChunks);
                    totalChunks += embeddedChunks.size();
                    updatedFiles++;
                    processedFiles++;
                    appendLog(logs, "Indexed " + displayPath + " (" + embeddedChunks.size() + " chunk(s))");
                    publish(new IngestionProgress.Running(processedFiles, totalFiles, totalChunks, displayPath, logs));
                } catch (Exception fileError) {
                    processedFiles++;
                    appendLog(logs, "ERROR indexing " + displayPath + ": " + safeMessage(fileError));
                    publish(new IngestionProgress.Running(processedFiles, totalFiles, totalChunks, displayPath, logs));
                }
            }

            if (incrementalSync) {
                for (String existingSource : existingHashes.keySet()) {
                    if (!seenSources.contains(existingSource)) {
                        if (vectorStore.deleteDocument(config.dbPath(), existingSource)) {
                            deletedFiles++;
                            appendLog(logs, "Removed deleted file from index: " + existingSource);
                        }
                    }
                }
            }

            vectorStore.evictCache(config.dbPath());
            vectorStore.updateLastIndexedAt(config.dbPath(), ZonedDateTime.now(ZoneId.of("Europe/Paris")).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            if (incrementalSync) {
                appendLog(logs, "Sync completed: " + updatedFiles + " updated, " + skippedUnchanged
                        + " unchanged, " + deletedFiles + " deleted (" + totalChunks + " chunk(s) written) in "
                        + durationMs + " ms");
            } else {
                appendLog(logs, "Completed: " + processedFiles + " file(s), " + totalChunks + " chunk(s) in " + durationMs + " ms");
            }
            publish(new IngestionProgress.Completed(processedFiles, totalChunks, durationMs, logs));
        } catch (Throwable error) {
            String message = safeMessage(error);
            appendLog(logs, "FAILED: " + message);
            publish(new IngestionProgress.Failed(message, logs));
        } finally {
            running.set(false);
        }
    }

    private String resolveAndValidateExistingModel(DatabaseMetadata metadata, String requestedModel) {
        if (metadata == null || metadata.embedModel() == null || metadata.embedModel().isBlank()) {
            throw new IllegalStateException("Database metadata is missing embed_model");
        }
        String dbModel = metadata.embedModel().trim();
        if (requestedModel != null && !requestedModel.isBlank() && !dbModel.equals(requestedModel.trim())) {
            throw new IllegalStateException(
                    "Database was indexed with model '" + dbModel + "', cannot incrementally update with '"
                            + requestedModel.trim() + "'. Run a full re-index to switch models.");
        }
        if (!embeddingPort.supportsModel(dbModel)) {
            throw new IllegalStateException(
                    "Database model '" + dbModel + "' is not supported by this instance.");
        }
        return dbModel;
    }

    private void publish(IngestionProgress state) {
        progress.set(state);
        for (Consumer<IngestionProgress> listener : listeners) {
            try {
                listener.accept(state);
            } catch (Exception ignored) {
                // Keep ingestion resilient even if a subscriber fails
            }
        }
    }

    private static void appendLog(List<String> logs, String message) {
        String entry = "[" + LOG_TIME_FORMAT.format(Instant.now()) + "] " + message;
        logs.add(entry);
        while (logs.size() > MAX_LOG_ENTRIES) {
            logs.removeFirst();
        }
    }

    private static String relativizeSafe(Path rootDir, Path file) {
        try {
            return rootDir.relativize(file).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return file.getFileName().toString();
        }
    }

    private static String safeMessage(Throwable error) {
        if (error == null) {
            return "Unknown error";
        }
        String msg = error.getMessage();
        return (msg == null || msg.isBlank()) ? error.getClass().getSimpleName() : msg;
    }

    @Override
    public void close() {
        cancelRequested.set(true);
        executor.shutdownNow();
    }
}
