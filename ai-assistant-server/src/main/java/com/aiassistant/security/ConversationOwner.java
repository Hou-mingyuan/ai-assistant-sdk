package com.aiassistant.security;

import com.aiassistant.knowledge.KnowledgeIdentityResolver;
import com.aiassistant.knowledge.KnowledgeModels;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Server-verified conversation owner. Resolve before dispatching asynchronous work. Shared access
 * tokens, IP addresses and browser-provided labels are not user identities.
 */
public final class ConversationOwner {
    private static final KnowledgeIdentityResolver AUTHENTICATED =
            KnowledgeIdentityResolver.authenticatedPrincipal();
    private static final Pattern SESSION = Pattern.compile("[A-Za-z0-9_.:/-]{1,128}");
    private final String owner;

    private ConversationOwner(KnowledgeModels.Scope scope) {
        // Length framing preserves boundaries even if trusted identifiers contain punctuation.
        this.owner =
                "account-v1:"
                        + digest(
                                scope.tenantId().length()
                                        + ":"
                                        + scope.tenantId()
                                        + scope.userId());
    }

    /** Resolve a principal and its trusted tenant using the same rules as private knowledge. */
    public static ConversationOwner require(HttpServletRequest request) {
        if (request == null) throw unauthorized();
        try {
            return new ConversationOwner(AUTHENTICATED.resolve(request));
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() == 401) throw unauthorized();
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid conversation owner");
        }
    }

    /** Key passed to SessionStore. Stable across access-token rotation and replica changes. */
    public String storageKey() {
        return owner;
    }

    /** Key passed to ConversationMemoryProvider. Never use a client session ID by itself. */
    public String memoryKey(String sessionId) {
        if (!supportsMemory(sessionId)) {
            throw new IllegalArgumentException("Invalid conversation ID");
        }
        // The separator cannot occur in a legacy HTTP session ID. Do not read old unscoped data.
        return "memory-v1~" + digest(owner + ":" + sessionId);
    }

    /** A host store can also use identifiers outside the HTTP chat contract. */
    public static boolean supportsMemory(String sessionId) {
        return sessionId != null && SESSION.matcher(sessionId).matches();
    }

    /** Chat remains stateless when an owner or a session is missing. */
    public static String optionalMemoryKey(HttpServletRequest request, String sessionId) {
        if (request == null || !supportsMemory(sessionId) || request.getUserPrincipal() == null)
            return null;
        try {
            return require(request).memoryKey(sessionId);
        } catch (ResponseStatusException denied) {
            return null;
        }
    }

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(
                HttpStatus.UNAUTHORIZED, "Saved conversations require an authenticated user");
    }

    private static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Conversation owner keys are unavailable", unavailable);
        }
    }
}
