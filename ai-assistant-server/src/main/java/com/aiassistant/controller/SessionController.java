package com.aiassistant.controller;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.model.SessionData;
import com.aiassistant.security.ConversationOwner;
import com.aiassistant.service.SessionStore;
import com.aiassistant.service.SessionStoreUnavailableException;
import com.aiassistant.spi.ConversationMemoryProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 保存的会话按服务端验证的租户和个人身份隔离。宿主可替换 {@link SessionStore}。 */
@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}/sessions")
public class SessionController {

    private final SessionStore sessionStore;
    private ConversationMemoryProvider memory;

    public SessionController(SessionStore sessionStore, AiAssistantProperties properties) {
        this.sessionStore = sessionStore;
    }

    @Autowired(required = false)
    void bindMemory(ConversationMemoryProvider memory) {
        this.memory = memory;
    }

    @ModelAttribute
    void privateResponse(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
    }

    @GetMapping
    public List<SessionData> list(HttpServletRequest request) {
        return sessionStore.list(resolveUserId(request));
    }

    @PostMapping
    public ResponseEntity<SessionData> create(
            HttpServletRequest request, @Valid @RequestBody SessionData body) {
        SessionData created = sessionStore.create(resolveUserId(request), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/{id}")
    public ResponseEntity<SessionData> get(
            HttpServletRequest request, @PathVariable("id") String id) {
        SessionData s = sessionStore.get(resolveUserId(request), id);
        return s != null ? ResponseEntity.ok(s) : ResponseEntity.notFound().build();
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> update(
            HttpServletRequest request,
            @PathVariable("id") String id,
            @Valid @RequestBody SessionData body) {
        SessionData updated = sessionStore.update(resolveUserId(request), id, body);
        return updated != null
                ? ResponseEntity.ok(updated)
                : ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("error", "session not found"));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable("id") String id) {
        var owner = ConversationOwner.require(request);
        String key = owner.storageKey();
        if (memory != null && ConversationOwner.supportsMemory(id)) {
            // An unknown saved-session ID must not act as a generic memory deletion request.
            if (sessionStore.get(key, id) == null) return ResponseEntity.notFound().build();
            try {
                memory.removeForSessionDeletion(owner.memoryKey(id));
            } catch (RuntimeException unavailable) {
                throw new SessionStoreUnavailableException(
                        "Conversation memory unavailable", unavailable);
            }
        }
        boolean deleted = sessionStore.delete(key, id);
        return deleted ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    private String resolveUserId(HttpServletRequest request) {
        return ConversationOwner.require(request).storageKey();
    }
}
