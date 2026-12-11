package com.ragmcp.studio.adapter.in.web.dto;

import java.util.Map;

public record DocumentHashesResponse(
        String dbPath,
        int count,
        Map<String, String> hashes
) {
}
