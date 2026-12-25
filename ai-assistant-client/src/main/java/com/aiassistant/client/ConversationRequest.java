package com.aiassistant.client;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Cancellation is tied to this request, never to a thread which may be reused. */
final class ConversationRequest {
    private volatile boolean cancelled;
    private CompletableFuture<?> pending;
    private InputStream body;

    void check() {
        if (cancelled) throw new CancellationException("Conversation request cancelled");
    }

    <T> HttpResponse<T> send(
            HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws Exception {
        CompletableFuture<HttpResponse<T>> future;
        synchronized (this) {
            check();
            future = client.sendAsync(request, handler);
            pending = future;
        }
        // If interruption wins just after headers arrive, the future may already
        // own an input stream. Always close it, including that narrow race.
        future.thenAccept(
                response -> {
                    if (response.body() instanceof InputStream stream) {
                        synchronized (this) {
                            if (!cancelled) {
                                body = stream;
                                return;
                            }
                        }
                        close(stream);
                    }
                });
        try {
            HttpResponse<T> response = future.get();
            check();
            return response;
        } catch (InterruptedException e) {
            cancel();
            throw e;
        } catch (ExecutionException e) {
            check();
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
    }

    // Mark a detached request before another caller can start on the same conversation.
    // The potentially blocking transport close runs outside the conversation lock.
    void invalidate() {
        cancelled = true;
    }

    void cancel() {
        CompletableFuture<?> current;
        InputStream input;
        synchronized (this) {
            cancelled = true;
            current = pending;
            input = body;
        }
        if (current != null) current.cancel(true);
        if (input != null) close(input);
    }

    private static void close(InputStream input) {
        try {
            input.close();
        } catch (IOException ignored) {
            // The reader may already have closed it on another thread.
        }
    }
}
