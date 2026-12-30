package com.ragmcp.studio.domain.port;

import com.ragmcp.studio.domain.model.Chunk;
import com.ragmcp.studio.domain.model.DatabaseMetadata;
import com.ragmcp.studio.domain.model.ScoredChunk;
import com.ragmcp.studio.domain.model.SourceSummary;

import java.util.List;
import java.util.Map;

public interface VectorStorePort {

    boolean databaseExists(String dbPath);

    void initializeDatabase(String dbPath, String embedModel, int dimensions);

    void saveChunks(String dbPath, List<Chunk> chunks);

    void replaceDocumentChunks(String dbPath, String source, String contentHash, List<Chunk> chunks);

    boolean deleteDocument(String dbPath, String source);

    Map<String, String> listDocumentHashes(String dbPath);

    DatabaseMetadata readMetadata(String dbPath);

    List<SourceSummary> listIndexedSources(String dbPath);

    List<ScoredChunk> searchByVector(String dbPath, float[] queryEmbedding, int limit);

    List<ScoredChunk> searchByFts5(String dbPath, String query, int limit);

    void evictCache(String dbPath);

    void updateLastIndexedAt(String dbPath, String lastIndexedAt);
}
