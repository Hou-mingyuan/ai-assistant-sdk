package com.aiassistant.knowledge;

import com.aiassistant.config.AiAssistantAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Host extension point: identity must come from authenticated server-side claims, never headers.
 */
@FunctionalInterface
public interface KnowledgeIdentityResolver {
    KnowledgeModels.Scope resolve(HttpServletRequest request);

    static KnowledgeModels.Scope requireScope(
            KnowledgeIdentityResolver resolver, HttpServletRequest request) {
        var scope = resolver.resolve(request);
        if (scope == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Missing knowledge identity");
        }
        return scope;
    }

    /** A host may expose a verified tenant alongside its authenticated servlet principal. */
    interface TenantPrincipal extends Principal {
        String tenantId();
    }

    static KnowledgeIdentityResolver authenticatedPrincipal() {
        return request -> {
            Principal principal = request.getUserPrincipal();
            String user = principal == null ? null : principal.getName();
            if (user == null || user.isBlank()) {
                throw new ResponseStatusException(
                        HttpStatus.UNAUTHORIZED,
                        "Knowledge base requires an authenticated user principal");
            }
            String tenant;
            Object verified = request.getAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE);
            if (verified != null && (!(verified instanceof String value) || value.isBlank())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid verified tenant");
            }
            if (principal instanceof TenantPrincipal tenantPrincipal) {
                tenant = tenantPrincipal.tenantId();
                if (verified != null && !verified.equals(tenant)) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN, "Conflicting verified tenants");
                }
            } else if (verified instanceof String value) {
                tenant = value;
            } else {
                // A plain authenticated principal supports a single-tenant host. A client cannot
                // select another tenant with an unsigned header, even when shared auth is enabled.
                if (request.getHeader("X-Tenant-Id") != null) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN, "Knowledge base requires a verified tenant");
                }
                tenant = "default";
            }
            try {
                return new KnowledgeModels.Scope(tenant, user);
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN, "Invalid verified identity");
            }
        };
    }
}
