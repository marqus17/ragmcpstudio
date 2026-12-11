package com.ragmcp.studio.adapter.in.web.dto;

public record UpsertDocumentRequest(
        String dbPath,
        String source,
        String title,
        String content,
        String contentHash,
        Integer chunkSize,
        Integer chunkOverlap,
        String embedModel
) {
}
