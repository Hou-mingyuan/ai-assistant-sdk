package com.aiassistant.database;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.knowledge.KnowledgeIdentityResolver;
import java.util.Objects;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** One request, including retries. Never cache this object across users or conversations. */
final class DatabaseAuthorization {
    private final DatabaseAccessSettings settings;
    private final DatabaseAccessPolicy policy;

    DatabaseAuthorization(DatabaseAccessSettings settings, DatabaseAccessPolicy policy) {
        this.settings = Objects.requireNonNull(settings);
        this.policy = policy;
        if (policy != null && (shared() || !settings.tables().isEmpty()))
            throw new IllegalArgumentException(
                    "Choose either database access mappings or one policy bean");
    }

    private boolean shared() {
        return settings.mode() == DatabaseAccessSettings.Mode.SHARED_READER;
    }

    Access check(String tenant) {
        try {
            if (!(RequestContextHolder.getRequestAttributes()
                    instanceof ServletRequestAttributes attrs)) {
                if (shared() && "default".equals(tenant)) return new Access(null, null);
                throw denied();
            }
            var request = attrs.getRequest();
            String user = null;
            if (request.getUserPrincipal() != null) {
                // Same verified identity rules used for private documents. Never trust X-Tenant-Id.
                var identity = KnowledgeIdentityResolver.authenticatedPrincipal().resolve(request);
                if (!tenant.equals(identity.tenantId())) throw denied();
                user = identity.userId();
            } else if (shared()
                    && "default".equals(tenant)
                    && request.getAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE) == null
                    && request.getHeader("X-Tenant-Id") == null) {
                return new Access(null, null);
            } else if (policy != null
                    || !tenant.equals(
                            request.getAttribute(
                                    AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE))) {
                throw denied();
            }
            if (shared()) return new Access(user, null);
            var grant =
                    policy == null
                            ? settings.resolve(tenant, user)
                            : policy.resolve(new DatabaseAccessPolicy.Subject(tenant, user));
            if (grant == null) throw denied();
            return new Access(user, grant);
        } catch (RuntimeException unavailable) {
            // Authorization lookup errors can contain host data. Never return or log that detail.
            throw denied();
        }
    }

    private static DatabasePermissionException denied() {
        return new DatabasePermissionException();
    }

    record Access(String user, DatabaseAccessPolicy.Grant grant) {
        PgCatalog visible(PgCatalog catalog) {
            return grant == null ? catalog : catalog.restrict(grant);
        }

        @Override
        public String toString() {
            return "DatabaseAccess[redacted]";
        }
    }

    void recheck(String tenant, Access expected) {
        if (!expected.equals(check(tenant))) throw denied();
    }
}
