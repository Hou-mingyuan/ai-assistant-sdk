package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.security.Principal;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.WebUtils;

class StreamRequestContextRequestAttributesTest {
    @AfterEach
    void clearRequestAttributes() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void requestScopedAttributesRemainOwnedByTheOriginalAttributes() {
        var request = new MockHttpServletRequest();
        request.setAttribute("existing", "original-value");
        var original = spy(new ServletRequestAttributes(request));
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();

        try (var ignored = captured.attach()) {
            var snapshot = servletAttributes();
            assertNotSame(original, snapshot);
            clearInvocations(original);

            assertEquals(
                    "original-value",
                    snapshot.getAttribute("existing", RequestAttributes.SCOPE_REQUEST));
            snapshot.setAttribute("added", "worker-value", RequestAttributes.SCOPE_REQUEST);
            assertEquals("worker-value", request.getAttribute("added"));
            assertTrue(
                    Arrays.asList(snapshot.getAttributeNames(RequestAttributes.SCOPE_REQUEST))
                            .containsAll(java.util.List.of("existing", "added")));
            snapshot.removeAttribute("existing", RequestAttributes.SCOPE_REQUEST);
            assertNull(request.getAttribute("existing"));

            original.setAttribute("from-original", "visible", RequestAttributes.SCOPE_REQUEST);
            assertEquals(
                    "visible",
                    snapshot.getAttribute("from-original", RequestAttributes.SCOPE_REQUEST));
            verify(original).getAttribute("existing", RequestAttributes.SCOPE_REQUEST);
            verify(original).setAttribute("added", "worker-value", RequestAttributes.SCOPE_REQUEST);
            verify(original).getAttributeNames(RequestAttributes.SCOPE_REQUEST);
            verify(original).removeAttribute("existing", RequestAttributes.SCOPE_REQUEST);
        }

        assertSame(original, RequestContextHolder.getRequestAttributes());
        verify(original, never()).requestCompleted();
    }

    @Test
    void sessionAttributesSessionIdAndMutexDelegateToTheOriginalAttributes() {
        var request = new MockHttpServletRequest();
        var session = request.getSession();
        var mutex = new Object();
        session.setAttribute(WebUtils.SESSION_MUTEX_ATTRIBUTE, mutex);
        session.setAttribute("existing", "session-value");
        var original = spy(new ServletRequestAttributes(request));
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();

        try (var ignored = captured.attach()) {
            var snapshot = servletAttributes();
            clearInvocations(original);

            assertEquals(
                    "session-value",
                    snapshot.getAttribute("existing", RequestAttributes.SCOPE_SESSION));
            snapshot.setAttribute("added", "worker-value", RequestAttributes.SCOPE_SESSION);
            assertEquals("worker-value", session.getAttribute("added"));
            assertTrue(
                    Arrays.asList(snapshot.getAttributeNames(RequestAttributes.SCOPE_SESSION))
                            .containsAll(java.util.List.of("existing", "added")));
            snapshot.removeAttribute("existing", RequestAttributes.SCOPE_SESSION);
            assertNull(session.getAttribute("existing"));
            assertEquals(session.getId(), snapshot.getSessionId());
            assertSame(mutex, snapshot.getSessionMutex());
            assertSame(session, snapshot.resolveReference(RequestAttributes.REFERENCE_SESSION));
            assertNull(snapshot.resolveReference("unknown-reference"));

            verify(original).getAttribute("existing", RequestAttributes.SCOPE_SESSION);
            verify(original).setAttribute("added", "worker-value", RequestAttributes.SCOPE_SESSION);
            verify(original).getAttributeNames(RequestAttributes.SCOPE_SESSION);
            verify(original).removeAttribute("existing", RequestAttributes.SCOPE_SESSION);
            verify(original).getSessionId();
            verify(original).getSessionMutex();
            verify(original).resolveReference(RequestAttributes.REFERENCE_SESSION);
            verify(original).resolveReference("unknown-reference");
        }

        assertSame(original, RequestContextHolder.getRequestAttributes());
        verify(original, never()).requestCompleted();
    }

    @Test
    void requestReferenceUsesTheCapturedPrincipalAndPreservesTheOriginalResponse() {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        Principal alice = () -> "alice";
        request.setUserPrincipal(alice);
        var original = new ServletRequestAttributes(request, response);
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();
        request.setUserPrincipal(() -> "bob");

        try (var ignored = captured.attach()) {
            var snapshot = servletAttributes();
            var fixedRequest = snapshot.getRequest();
            assertNotSame(request, fixedRequest);
            assertSame(alice, fixedRequest.getUserPrincipal());
            assertSame(
                    fixedRequest, snapshot.resolveReference(RequestAttributes.REFERENCE_REQUEST));
            assertSame(response, snapshot.getResponse());
            assertEquals("bob", request.getUserPrincipal().getName());
        }

        assertSame(original, RequestContextHolder.getRequestAttributes());
    }

    @Test
    void onlyTheOriginalLifecycleRunsRequestAndSessionDestructionCallbacks() {
        var request = new MockHttpServletRequest();
        var session = request.getSession();
        var original = spy(new ServletRequestAttributes(request));
        var requestDestructions = new AtomicInteger();
        var sessionDestructions = new AtomicInteger();
        Runnable requestCallback = requestDestructions::incrementAndGet;
        Runnable sessionCallback = sessionDestructions::incrementAndGet;
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();
        ServletRequestAttributes snapshot;

        try (var ignored = captured.attach()) {
            snapshot = servletAttributes();
            snapshot.registerDestructionCallback(
                    "request-bean", requestCallback, RequestAttributes.SCOPE_REQUEST);
            snapshot.registerDestructionCallback(
                    "session-bean", sessionCallback, RequestAttributes.SCOPE_SESSION);
            verify(original)
                    .registerDestructionCallback(
                            "request-bean", requestCallback, RequestAttributes.SCOPE_REQUEST);
            verify(original)
                    .registerDestructionCallback(
                            "session-bean", sessionCallback, RequestAttributes.SCOPE_SESSION);

            snapshot.requestCompleted();
            assertEquals(0, requestDestructions.get());
            assertEquals(0, sessionDestructions.get());
            verify(original, never()).requestCompleted();
        }

        assertSame(original, RequestContextHolder.getRequestAttributes());
        snapshot.requestCompleted();
        assertEquals(0, requestDestructions.get());
        assertEquals(0, sessionDestructions.get());
        verify(original, never()).requestCompleted();

        original.requestCompleted();
        original.requestCompleted();
        assertEquals(1, requestDestructions.get());
        assertEquals(0, sessionDestructions.get());
        session.invalidate();
        assertEquals(1, requestDestructions.get());
        assertEquals(1, sessionDestructions.get());
    }

    @Test
    void removingAttributesAlsoRemovesTheirOriginalDestructionCallbacks() {
        var request = new MockHttpServletRequest();
        var session = request.getSession();
        var original = new ServletRequestAttributes(request);
        var requestDestructions = new AtomicInteger();
        var sessionDestructions = new AtomicInteger();
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();

        try (var ignored = captured.attach()) {
            var snapshot = servletAttributes();
            snapshot.setAttribute("request-bean", new Object(), RequestAttributes.SCOPE_REQUEST);
            snapshot.registerDestructionCallback(
                    "request-bean",
                    requestDestructions::incrementAndGet,
                    RequestAttributes.SCOPE_REQUEST);
            snapshot.setAttribute("session-bean", new Object(), RequestAttributes.SCOPE_SESSION);
            snapshot.registerDestructionCallback(
                    "session-bean",
                    sessionDestructions::incrementAndGet,
                    RequestAttributes.SCOPE_SESSION);
            snapshot.removeAttribute("request-bean", RequestAttributes.SCOPE_REQUEST);
            assertNull(request.getAttribute("request-bean"));
            assertEquals(0, requestDestructions.get());
            snapshot.removeAttribute("session-bean", RequestAttributes.SCOPE_SESSION);
            assertNull(session.getAttribute("session-bean"));
        }

        // Removing Spring's session binding listener may itself run its destruction callback.
        int sessionDestructionsAfterRemoval = sessionDestructions.get();
        original.requestCompleted();
        session.invalidate();
        assertEquals(0, requestDestructions.get());
        assertEquals(sessionDestructionsAfterRemoval, sessionDestructions.get());
    }

    @Test
    void nonServletAttributesPassThroughAndRestoreAnExistingWorkerContext() {
        var original = mock(RequestAttributes.class);
        var worker = mock(RequestAttributes.class);
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();
        RequestContextHolder.setRequestAttributes(worker);

        try (var ignored = captured.attach()) {
            assertSame(original, RequestContextHolder.getRequestAttributes());
        }

        assertSame(worker, RequestContextHolder.getRequestAttributes());
    }

    @Test
    void attachingDoesNotReactivateACompletedOriginalRequestScope() {
        var request = new MockHttpServletRequest();
        Principal alice = () -> "alice";
        request.setUserPrincipal(alice);
        request.setAttribute("request-bean", new Object());
        var original = new ServletRequestAttributes(request);
        RequestContextHolder.setRequestAttributes(original);
        var captured = StreamRequestContext.capture();
        original.requestCompleted();

        try (var ignored = captured.attach()) {
            var snapshot = servletAttributes();
            assertSame(alice, snapshot.getRequest().getUserPrincipal());
            assertThrows(
                    IllegalStateException.class,
                    () -> snapshot.getAttribute("request-bean", RequestAttributes.SCOPE_REQUEST));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            snapshot.setAttribute(
                                    "new-bean", new Object(), RequestAttributes.SCOPE_REQUEST));
            assertThrows(
                    IllegalStateException.class,
                    () -> snapshot.getAttributeNames(RequestAttributes.SCOPE_REQUEST));
        }

        assertSame(original, RequestContextHolder.getRequestAttributes());
    }

    private static ServletRequestAttributes servletAttributes() {
        return assertInstanceOf(
                ServletRequestAttributes.class, RequestContextHolder.getRequestAttributes());
    }
}
