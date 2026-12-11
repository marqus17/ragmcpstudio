package com.ragmcp.studio.domain.model;

public record DocumentUpsertResult(
        String dbPath,
        String source,
        String contentHash,
        int chunkCount,
        String embedModel,
        boolean skipped
) {
}
