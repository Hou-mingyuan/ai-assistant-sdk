package com.aiassistant.service.llm;

import com.aiassistant.config.TenantContext;
import com.aiassistant.execution.ExecutionIdentity;
import com.aiassistant.execution.ExecutionIdentityContext;
import com.aiassistant.observability.ExecutionProgress;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.security.Principal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Request-owned context captured before asynchronous stream initialization. Attach separately on
 * every worker that invokes host callbacks; attachment does not propagate to other threads or
 * transfer ownership of the servlet request lifecycle. Host-specific thread-locals are not copied.
 * Original request-scoped attributes remain subject to their container-owned lifetime. Restoring
 * RequestContextHolder preserves its visible attributes object, using a non-inheritable binding.
 */
public final class StreamRequestContext {
    private final TenantContext.TenantInfo tenant;
    private final RequestAttributes requestAttributes;
    private final Map<String, String> mdc;
    private final Consumer<ExecutionProgress.Event> progress;
    private final ExecutionIdentity identity;

    private StreamRequestContext(
            TenantContext.TenantInfo tenant,
            RequestAttributes requestAttributes,
            Map<String, String> mdc,
            Consumer<ExecutionProgress.Event> progress,
            ExecutionIdentity identity) {
        this.tenant = tenant;
        this.requestAttributes = requestAttributes;
        this.mdc = mdc;
        this.progress = progress;
        this.identity = identity;
    }

    /** Capture on the authenticated calling thread, before returning or scheduling a publisher. */
    public static StreamRequestContext capture() {
        return capture(ExecutionIdentityContext.current().orElse(null));
    }

    /** Capture with an explicit server-owned execution identity. */
    public static StreamRequestContext capture(ExecutionIdentity identity) {
        var baseline = captureBindings();
        RequestAttributes attributes = baseline.requestAttributes;
        if (attributes instanceof ServletRequestAttributes servlet) {
            // Security wrappers may consult their own thread-local on every principal lookup.
            // Preserve the trusted Principal object, including host-specific principal interfaces.
            // Restore each host getter separately, so the name lookup also sees the raw baseline.
            Principal principal =
                    baseline.readIdentity(identity, () -> servlet.getRequest().getUserPrincipal());
            String remoteUser =
                    principal == null ? null : baseline.readIdentity(identity, principal::getName);
            var request =
                    new HttpServletRequestWrapper(servlet.getRequest()) {
                        @Override
                        public Principal getUserPrincipal() {
                            return principal;
                        }

                        @Override
                        public String getRemoteUser() {
                            return remoteUser;
                        }
                    };
            attributes = new CapturedServletAttributes(servlet, request);
        }
        return new StreamRequestContext(
                baseline.tenant, attributes, baseline.mdc, baseline.progress, identity);
    }

    /** The identity captured by this context, when the caller supplied one. */
    public Optional<ExecutionIdentity> identity() {
        return Optional.ofNullable(identity);
    }

    /** Identity attached to the current worker, when one has been explicitly installed. */
    public static Optional<ExecutionIdentity> currentIdentity() {
        return ExecutionIdentityContext.current();
    }

    /** Snapshot raw thread bindings for restoration without resolving a worker's host identity. */
    static StreamRequestContext captureBindings() {
        return new StreamRequestContext(
                TenantContext.get(),
                RequestContextHolder.getRequestAttributes(),
                MDC.getCopyOfContextMap(),
                ExecutionProgress.capture(),
                ExecutionIdentityContext.current().orElse(null));
    }

    private <T> T readIdentity(ExecutionIdentity identity, Supplier<T> lookup) {
        try (var ignored =
                new AttachedScope(
                        Thread.currentThread(),
                        tenant,
                        requestAttributes,
                        mdc,
                        ExecutionProgress.attachForRequest(progress),
                        identity)) {
            return lookup.get();
        }
    }

    /**
     * Install on the current worker and restore its previous context when closed on that thread.
     */
    public Scope attach() {
        var attached =
                new AttachedScope(
                        Thread.currentThread(),
                        TenantContext.get(),
                        RequestContextHolder.getRequestAttributes(),
                        MDC.getCopyOfContextMap(),
                        ExecutionProgress.attachForRequest(progress),
                        identity);
        try {
            setTenant(tenant);
            setRequestAttributes(requestAttributes);
            setMdc(mdc);
            return attached;
        } catch (RuntimeException | Error failure) {
            try {
                attached.close();
            } catch (RuntimeException | Error restorationFailure) {
                failure.addSuppressed(restorationFailure);
            }
            throw failure;
        }
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static void setTenant(TenantContext.TenantInfo tenant) {
        if (tenant == null) TenantContext.clear();
        else TenantContext.set(tenant);
    }

    private static void setRequestAttributes(RequestAttributes attributes) {
        if (attributes == null) RequestContextHolder.resetRequestAttributes();
        else RequestContextHolder.setRequestAttributes(attributes);
    }

    private static void setMdc(Map<String, String> values) {
        if (values == null) MDC.clear();
        else MDC.setContextMap(new HashMap<>(values));
    }

    private static final class AttachedScope implements Scope {
        private final Thread thread;
        private final TenantContext.TenantInfo previousTenant;
        private final RequestAttributes previousRequest;
        private final Map<String, String> previousMdc;
        private final ExecutionProgress.Scope previousProgress;
        private final ExecutionIdentityContext.Scope identityScope;
        private boolean closed;

        private AttachedScope(
                Thread thread,
                TenantContext.TenantInfo previousTenant,
                RequestAttributes previousRequest,
                Map<String, String> previousMdc,
                ExecutionProgress.Scope previousProgress,
                ExecutionIdentity identity) {
            this.thread = thread;
            this.previousTenant = previousTenant;
            this.previousRequest = previousRequest;
            this.previousMdc = previousMdc;
            this.previousProgress = previousProgress;
            this.identityScope = ExecutionIdentityContext.install(identity);
        }

        @Override
        public void close() {
            if (Thread.currentThread() != thread)
                throw new IllegalStateException(
                        "Stream context must be closed on its attaching thread");
            if (closed) return;
            // Reject out-of-order closes before changing any other binding. The caller can
            // still close the inner scope and retry this one on the same worker.
            identityScope.close();
            closed = true;
            try {
                setMdc(previousMdc);
            } finally {
                try {
                    // A read-only capture must preserve an unchanged inheritable request binding.
                    if (RequestContextHolder.getRequestAttributes() != previousRequest) {
                        setRequestAttributes(previousRequest);
                    }
                } finally {
                    try {
                        setTenant(previousTenant);
                    } finally {
                        previousProgress.close();
                    }
                }
            }
        }
    }

    /**
     * A principal-stable servlet view with attribute operations owned by the original request.
     * Creating or detaching this view must not run destruction callbacks or complete that request.
     */
    private static final class CapturedServletAttributes extends ServletRequestAttributes {
        private final ServletRequestAttributes original;

        private CapturedServletAttributes(
                ServletRequestAttributes original, HttpServletRequest request) {
            super(request, original.getResponse());
            this.original = original;
        }

        @Override
        public Object getAttribute(String name, int scope) {
            return original.getAttribute(name, scope);
        }

        @Override
        public void setAttribute(String name, Object value, int scope) {
            original.setAttribute(name, value, scope);
        }

        @Override
        public void removeAttribute(String name, int scope) {
            original.removeAttribute(name, scope);
        }

        @Override
        public String[] getAttributeNames(int scope) {
            return original.getAttributeNames(scope);
        }

        @Override
        public void registerDestructionCallback(String name, Runnable callback, int scope) {
            original.registerDestructionCallback(name, callback, scope);
        }

        @Override
        public Object resolveReference(String key) {
            return REFERENCE_REQUEST.equals(key) ? getRequest() : original.resolveReference(key);
        }

        @Override
        public String getSessionId() {
            return original.getSessionId();
        }

        @Override
        public Object getSessionMutex() {
            return original.getSessionMutex();
        }

        @Override
        public void requestCompleted() {
            // The container or original request binding remains the sole lifecycle owner.
        }

        @Override
        protected void updateAccessedSessionAttributes() {
            // Session access bookkeeping is delegated to the original RequestAttributes.
        }
    }
}
