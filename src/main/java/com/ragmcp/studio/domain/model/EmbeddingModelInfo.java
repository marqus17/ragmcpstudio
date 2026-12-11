package com.ragmcp.studio.domain.model;

import java.util.Objects;

public record EmbeddingModelInfo(
        String id,
        String displayName,
        int dimensions,
        int maxTokens,
        String sizeEstimate,
        String languages,
        String retrievalType,
        String specialty,
        String strengths,
        String tradeoffs,
        boolean recommended
) {
    public EmbeddingModelInfo {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("displayName must not be blank");
        }
        if (dimensions <= 0) {
            throw new IllegalArgumentException("dimensions must be > 0");
        }
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be > 0");
        }
        sizeEstimate = Objects.requireNonNullElse(sizeEstimate, "");
        languages = Objects.requireNonNullElse(languages, "");
        retrievalType = Objects.requireNonNullElse(retrievalType, "");
        specialty = Objects.requireNonNullElse(specialty, "");
        strengths = Objects.requireNonNullElse(strengths, "");
        tradeoffs = Objects.requireNonNullElse(tradeoffs, "");
    }
}
