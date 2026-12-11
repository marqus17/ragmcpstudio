package com.ragmcp.studio.adapter.in.web.dto;

public record DocumentDeleteResponse(
        String dbPath,
        String source,
        boolean deleted
) {
}
