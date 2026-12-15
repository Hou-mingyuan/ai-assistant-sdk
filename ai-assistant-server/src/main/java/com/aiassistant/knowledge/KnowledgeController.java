package com.aiassistant.knowledge;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/** Authenticated private-document lifecycle and evidence search; no public anonymous fallback. */
@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}/knowledge")
public class KnowledgeController {
    private final KnowledgeService service;
    private final KnowledgeIdentityResolver identities;

    public KnowledgeController(KnowledgeService service, KnowledgeIdentityResolver identities) {
        this.service = service;
        this.identities = identities;
    }

    @GetMapping("/capabilities")
    public KnowledgeModels.Capabilities capabilities(HttpServletRequest request) {
        KnowledgeIdentityResolver.requireScope(identities, request);
        return service.capabilities();
    }

    @GetMapping("/documents")
    public List<KnowledgeModels.DocumentSummary> list(
            HttpServletRequest request,
            @RequestParam(value = "collection", defaultValue = "default") String collection) {
        return service.list(
                KnowledgeIdentityResolver.requireScope(identities, request), collection);
    }

    @PostMapping(value = "/documents", consumes = "multipart/form-data")
    public ResponseEntity<KnowledgeModels.DocumentSummary> upload(
            HttpServletRequest request,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "collection", defaultValue = "default") String collection,
            @RequestParam(value = "replaceId", required = false) String replaceId,
            @RequestParam(value = "policyKey", required = false) String policyKey,
            @RequestParam(value = "effectiveFrom", required = false) String effectiveFrom,
            @RequestParam(value = "effectiveUntil", required = false) String effectiveUntil,
            @RequestParam(value = "policyAudience", required = false) String policyAudience) {
        var scope = KnowledgeIdentityResolver.requireScope(identities, request);
        var policy = policy(policyKey, effectiveFrom, effectiveUntil, policyAudience);
        var result = service.upload(scope, collection, file, replaceId, policy);
        return ResponseEntity.status(
                        replaceId == null || replaceId.isBlank()
                                ? HttpStatus.CREATED
                                : HttpStatus.OK)
                .body(result);
    }

    public ResponseEntity<KnowledgeModels.DocumentSummary> upload(
            HttpServletRequest request,
            MultipartFile file,
            String collection,
            String replaceId,
            String policyKey,
            String effectiveFrom,
            String effectiveUntil) {
        return upload(
                request,
                file,
                collection,
                replaceId,
                policyKey,
                effectiveFrom,
                effectiveUntil,
                null);
    }

    public ResponseEntity<KnowledgeModels.DocumentSummary> upload(
            HttpServletRequest request, MultipartFile file, String collection, String replaceId) {
        return upload(request, file, collection, replaceId, null, null, null);
    }

    static KnowledgePolicy policy(String key, String effectiveFrom, String effectiveUntil) {
        return policy(key, effectiveFrom, effectiveUntil, null);
    }

    static KnowledgePolicy policy(
            String key, String effectiveFrom, String effectiveUntil, String audience) {
        if (key == null && effectiveFrom == null && effectiveUntil == null && audience == null)
            return null;
        try {
            return new KnowledgePolicy(
                    key, effectiveFrom, effectiveUntil, KnowledgePolicy.Audience.parse(audience));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Invalid knowledge policy metadata");
        }
    }

    @DeleteMapping("/documents/{id}")
    public ResponseEntity<Void> delete(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @RequestParam(value = "collection", defaultValue = "default") String collection) {
        return service.delete(
                        KnowledgeIdentityResolver.requireScope(identities, request), collection, id)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    @PostMapping("/search")
    public KnowledgeModels.SearchResult search(
            HttpServletRequest request, @RequestBody SearchRequest body) {
        return service.search(
                KnowledgeIdentityResolver.requireScope(identities, request),
                body.collection(),
                body.query(),
                body.limit() == null ? 5 : body.limit(),
                body.retrievalMode(),
                body.asOf());
    }

    public record SearchRequest(
            String collection, String query, Integer limit, String retrievalMode, String asOf) {
        public SearchRequest(String collection, String query, Integer limit, String retrievalMode) {
            this(collection, query, limit, retrievalMode, null);
        }

        public SearchRequest(String collection, String query, Integer limit) {
            this(collection, query, limit, null);
        }
    }
}
