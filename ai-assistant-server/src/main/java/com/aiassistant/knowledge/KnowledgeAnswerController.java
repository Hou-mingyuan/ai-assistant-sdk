package com.aiassistant.knowledge;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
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
        if (body.question() == null
                || body.question().isBlank()
                || body.question().length() > 512) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Knowledge question must contain 1-512 characters");
        }
        return answers.answer(
                scope,
                body.collection(),
                body.question(),
                body.limit() == null ? 5 : body.limit(),
                body.model(),
                request,
                body.asOf());
    }

    public record AnswerRequest(
            String collection, String question, Integer limit, String model, String asOf) {
        public AnswerRequest(String collection, String question, Integer limit, String model) {
            this(collection, question, limit, model, null);
        }
    }
}
