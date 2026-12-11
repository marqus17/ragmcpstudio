package com.ragmcp.studio.domain.port;

import com.ragmcp.studio.domain.model.EmbeddingModelInfo;

import java.util.List;

public interface EmbeddingPort {

    String modelName();

    int dimensions();

    float[] embedDocument(String text);

    float[] embedQuery(String text);

    default List<EmbeddingModelInfo> availableModels() {
        return List.of(new EmbeddingModelInfo(
                modelName(),
                modelName(),
                dimensions(),
                512,
                "",
                "",
                "",
                "",
                "",
                "",
                true
        ));
    }

    default boolean supportsModel(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        return availableModels().stream().anyMatch(m -> m.id().equals(modelId));
    }

    default EmbeddingModelInfo modelInfo(String modelId) {
        String resolved = (modelId == null || modelId.isBlank()) ? modelName() : modelId.trim();
        return availableModels().stream()
                .filter(m -> m.id().equals(resolved))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported embedding model: " + resolved));
    }

    default float[] embedDocument(String modelId, String text) {
        if (modelId == null || modelId.isBlank() || modelName().equals(modelId.trim())) {
            return embedDocument(text);
        }
        throw new IllegalArgumentException("Unsupported embedding model: " + modelId);
    }

    default float[] embedQuery(String modelId, String text) {
        if (modelId == null || modelId.isBlank() || modelName().equals(modelId.trim())) {
            return embedQuery(text);
        }
        throw new IllegalArgumentException("Unsupported embedding model: " + modelId);
    }
}
