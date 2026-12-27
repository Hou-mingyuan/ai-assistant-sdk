package com.aiassistant.knowledge;

import com.aiassistant.knowledge.grounding.KnowledgeCitationMismatchException;
import com.aiassistant.service.llm.KnowledgeOutputLimitException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Explicit knowledge answer API, separate from automatic chat and database routing. */
@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}/knowledge")
public final class KnowledgeAnswerController {
    private final KnowledgeAnswerService answers;
    private final KnowledgeIdentityResolver identities;

    public KnowledgeAnswerController(
            KnowledgeAnswerService answers, KnowledgeIdentityResolver identities) {
        this.answers = answers;
        this.identities = identities;
    }

    @PostMapping("/answer")
    public KnowledgeModels.AnswerResult answer(
            HttpServletRequest request, @RequestBody AnswerRequest body) {
        var scope = KnowledgeIdentityResolver.requireScope(identities, request);
        checkQuestion(body);
        return answerWithinScope(request, body, scope, null);
    }

    /** A separate route prevents older hosts from silently ignoring a selection. */
    @PostMapping("/documents/{id}/versions/{version}/answer")
    public KnowledgeModels.AnswerResult answerDocument(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @PathVariable("version") String version,
            @RequestBody AnswerRequest body) {
        var scope = KnowledgeIdentityResolver.requireScope(identities, request);
        checkQuestion(body);
        KnowledgeDocumentRef selected;
        try {
            if (!version.matches("[1-9][0-9]{0,9}")) throw new IllegalArgumentException();
            selected = new KnowledgeDocumentRef(id, Integer.parseInt(version));
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Invalid knowledge document reference");
        }
        return answerWithinScope(request, body, scope, selected);
    }

    private KnowledgeModels.AnswerResult answerWithinScope(
            HttpServletRequest request,
            AnswerRequest body,
            KnowledgeModels.Scope scope,
            KnowledgeDocumentRef selected) {
        // Only the request thread can access the servlet request. Transport workers retain the
        // original verified scope and independently reauthorize each source through the store.
        var owner = Thread.currentThread();
        Runnable verifyIdentity =
                () -> {
                    if (Thread.currentThread() == owner
                            && !scope.equals(
                                    KnowledgeIdentityResolver.requireScope(identities, request)))
                        throw new ResponseStatusException(
                                HttpStatus.FORBIDDEN, "Knowledge identity changed");
                };
        var result =
                answers.answerForRequest(
                        scope,
                        body.collection(),
                        body.question(),
                        body.limit() == null ? 5 : body.limit(),
                        body.model(),
                        request,
                        body.asOf(),
                        selected,
                        verifyIdentity);
        verifyIdentity.run();
        KnowledgeService.checkContextCancellation();
        return result;
    }

    @ExceptionHandler(KnowledgeOutputLimitException.class)
    ResponseEntity<Map<String, Object>> outputLimit() {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(
                        Map.of(
                                "status",
                                502,
                                "errorCode",
                                "KNOWLEDGE_OUTPUT_LIMIT",
                                "message",
                                "The answer was cut short. Try asking about one item at a time."));
    }

    @ExceptionHandler(KnowledgeCitationMismatchException.class)
    ResponseEntity<Map<String, Object>> citationMismatch() {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(
                        Map.of(
                                "status",
                                502,
                                "errorCode",
                                "KNOWLEDGE_CITATION_MISMATCH",
                                "message",
                                "The citations could not be verified. Try asking about one item at a time."));
    }

    private static void checkQuestion(AnswerRequest body) {
        if (body.question() == null
                || body.question().isBlank()
                || body.question().length() > 512) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Knowledge question must contain 1-512 characters");
        }
    }

    public record AnswerRequest(
            String collection, String question, Integer limit, String model, String asOf) {
        public AnswerRequest(String collection, String question, Integer limit, String model) {
            this(collection, question, limit, model, null);
        }
    }
}
