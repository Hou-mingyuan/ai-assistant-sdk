package com.aiassistant.knowledge;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Authenticated job APIs resolve the owner again for every request, including polling and cancel.
 */
@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}/knowledge/ingestions")
public class KnowledgeIngestionController {
    private final KnowledgeIngestionService service;
    private final KnowledgeIdentityResolver identities;

    public KnowledgeIngestionController(
            KnowledgeIngestionService service, KnowledgeIdentityResolver identities) {
        this.service = service;
        this.identities = identities;
    }

    @PostMapping(consumes = "multipart/form-data")
    public ResponseEntity<KnowledgeModels.IngestionJob> submit(
            HttpServletRequest request,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "collection", defaultValue = "default") String collection,
            @RequestParam(value = "replaceId", required = false) String replaceId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestParam(value = "policyKey", required = false) String policyKey,
            @RequestParam(value = "effectiveFrom", required = false) String effectiveFrom,
            @RequestParam(value = "effectiveUntil", required = false) String effectiveUntil,
            @RequestParam(value = "policyAudience", required = false) String policyAudience) {
        var scope = KnowledgeIdentityResolver.requireScope(identities, request);
        var policy =
                KnowledgeController.policy(
                        policyKey, effectiveFrom, effectiveUntil, policyAudience);
        return ResponseEntity.accepted()
                .body(service.submit(scope, collection, file, replaceId, idempotencyKey, policy));
    }

    public ResponseEntity<KnowledgeModels.IngestionJob> submit(
            HttpServletRequest request,
            MultipartFile file,
            String collection,
            String replaceId,
            String idempotencyKey,
            String policyKey,
            String effectiveFrom,
            String effectiveUntil) {
        return submit(
                request,
                file,
                collection,
                replaceId,
                idempotencyKey,
                policyKey,
                effectiveFrom,
                effectiveUntil,
                null);
    }

    public ResponseEntity<KnowledgeModels.IngestionJob> submit(
            HttpServletRequest request,
            MultipartFile file,
            String collection,
            String replaceId,
            String idempotencyKey) {
        return submit(request, file, collection, replaceId, idempotencyKey, null, null, null);
    }

    @GetMapping
    public List<KnowledgeModels.IngestionJob> list(
            HttpServletRequest request,
            @RequestParam(value = "collection", defaultValue = "default") String collection) {
        return service.list(
                KnowledgeIdentityResolver.requireScope(identities, request), collection);
    }

    @GetMapping("/{id}")
    public KnowledgeModels.IngestionJob get(
            HttpServletRequest request, @PathVariable("id") String id) {
        return service.get(KnowledgeIdentityResolver.requireScope(identities, request), id);
    }

    @DeleteMapping("/{id}")
    public KnowledgeModels.IngestionJob cancel(
            HttpServletRequest request, @PathVariable("id") String id) {
        return service.cancel(KnowledgeIdentityResolver.requireScope(identities, request), id);
    }
}
