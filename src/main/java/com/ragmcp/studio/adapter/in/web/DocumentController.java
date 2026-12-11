package com.ragmcp.studio.adapter.in.web;

import com.ragmcp.studio.adapter.in.web.dto.DocumentDeleteResponse;
import com.ragmcp.studio.adapter.in.web.dto.DocumentHashesResponse;
import com.ragmcp.studio.adapter.in.web.dto.UpsertDocumentRequest;
import com.ragmcp.studio.application.IngestionService;
import com.ragmcp.studio.domain.model.DocumentUpsertResult;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/documents")
public class DocumentController {

    private final IngestionService ingestionService;

    public DocumentController(IngestionService ingestionService) {
        this.ingestionService = Objects.requireNonNull(ingestionService, "ingestionService must not be null");
    }

    @GetMapping("/hashes")
    public DocumentHashesResponse listHashes(@RequestParam("dbPath") String dbPath) {
        Map<String, String> hashes = ingestionService.listDocumentHashes(dbPath);
        return new DocumentHashesResponse(dbPath.trim(), hashes.size(), hashes);
    }

    @PostMapping("/upsert")
    public DocumentUpsertResult upsert(@RequestBody UpsertDocumentRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        return ingestionService.upsertDocument(
                request.dbPath(),
                request.source(),
                request.title(),
                request.content(),
                request.contentHash(),
                request.chunkSize(),
                request.chunkOverlap(),
                request.embedModel()
        );
    }

    @DeleteMapping
    public DocumentDeleteResponse delete(
            @RequestParam("dbPath") String dbPath,
            @RequestParam("source") String source
    ) {
        boolean deleted = ingestionService.deleteDocument(dbPath, source);
        return new DocumentDeleteResponse(dbPath.trim(), source.trim(), deleted);
    }
}
