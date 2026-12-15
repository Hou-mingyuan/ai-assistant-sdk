package com.aiassistant.service.llm;

import com.aiassistant.execution.ChatTaskLease;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.AttributeKey;
import java.net.URI;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseCookie;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.http.client.reactive.ClientHttpResponse;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.util.MultiValueMap;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.util.context.ContextView;

/**
 * Physical ownership for the built-in HTTP/1.1 transport only. The built-in pool adapter observes
 * acquisition independently through its natural terminal signal. An opaque acquisition without that
 * adapter deliberately retains its ticket until a prepared request's channels have closed.
 */
final class NativeChatHttpConnector implements ClientHttpConnector {
    private static final Object CONTEXT_KEY = new Object();
    private static final AttributeKey<Exchange> OWNER =
            AttributeKey.valueOf(NativeChatHttpConnector.class.getName() + ".owner");
    private final ReactorClientHttpConnector delegate;
    private final ChatTaskLease lease;

    NativeChatHttpConnector(HttpClient instrumented, ChatTaskLease lease) {
        delegate = new ReactorClientHttpConnector(instrumented);
        this.lease = lease;
    }

    static HttpClient instrument(HttpClient client) {
        // An internal replay can begin another acquisition after the previous channel closes. The
        // existing application retry loop owns retries; each of its attempts gets a fresh ticket.
        return client.disableRetry(true)
                .doOnChannelInit(
                        (observer, channel, address) -> {
                            var exchange = current(observer.currentContext());
                            if (exchange != null) exchange.channel(channel);
                        })
                .doOnRequest(
                        (request, connection) -> {
                            var exchange = current(request.currentContextView());
                            if (exchange != null) exchange.requestPrepared(connection.channel());
                        })
                .doAfterResponseSuccess(
                        (response, connection) -> {
                            var exchange = current(response.currentContextView());
                            if (exchange != null) exchange.transportComplete(connection.channel());
                        })
                .mapConnect(
                        connect ->
                                Mono.deferContextual(
                                        context -> {
                                            var exchange = current(context);
                                            if (exchange == null) return connect;
                                            if (!exchange.acquiring())
                                                return Mono.error(new CancellationException());
                                            return connect.doOnError(ignored -> exchange.failed());
                                        }));
    }

    static Exchange current(ContextView context) {
        return context.getOrDefault(CONTEXT_KEY, null);
    }

    @Override
    public Mono<ClientHttpResponse> connect(
            HttpMethod method, URI uri, Function<? super ClientHttpRequest, Mono<Void>> callback) {
        return Mono.defer(
                () -> {
                    var exchange = new Exchange(lease.resource(), lease::check);
                    try {
                        return delegate.connect(method, uri, callback)
                                .map(response -> decorate(response, exchange))
                                .doOnError(ignored -> exchange.failed())
                                .doOnCancel(exchange::cancel)
                                .contextWrite(context -> context.put(CONTEXT_KEY, exchange));
                    } catch (RuntimeException | Error failure) {
                        exchange.failed();
                        throw failure;
                    }
                });
    }

    private static ClientHttpResponse decorate(ClientHttpResponse response, Exchange exchange) {
        return new ClientHttpResponse() {
            @Override
            public String getId() {
                return response.getId();
            }

            @Override
            public HttpStatusCode getStatusCode() {
                return response.getStatusCode();
            }

            @Override
            public HttpHeaders getHeaders() {
                return response.getHeaders();
            }

            @Override
            public MultiValueMap<String, ResponseCookie> getCookies() {
                return response.getCookies();
            }

            @Override
            public Flux<DataBuffer> getBody() {
                return response.getBody()
                        .doOnComplete(exchange::bodyComplete)
                        .doOnError(ignored -> exchange.failed())
                        .doOnCancel(exchange::bodyCancelled);
            }
        };
    }

    /** Only body+HTTP completion or the actual channel close future can end a started exchange. */
    static final class Exchange {
        private final ChatTaskLease.ResourceTicket ticket;
        private final Runnable activeCheck;
        private final ChannelFutureListener closed = ignored -> channelClosed();
        private final Set<Channel> channels = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Channel> closeRequested =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private Channel completedChannel;
        private int acquisitions;
        private boolean observedAcquisition;
        private boolean started,
                stopped,
                requestPrepared,
                transportComplete,
                bodyTerminal,
                released;

        Exchange(ChatTaskLease.ResourceTicket ticket) {
            this(ticket, () -> {});
        }

        Exchange(ChatTaskLease.ResourceTicket ticket, Runnable activeCheck) {
            this.ticket = ticket;
            this.activeCheck = activeCheck;
            ticket.bindCancellation(this::cancel);
        }

        synchronized boolean acquiring() {
            if (stopped || released) return false;
            started = true;
            return true;
        }

        boolean beginAcquisition() {
            stopIfInactive();
            synchronized (this) {
                observedAcquisition = true;
                if (stopped || released) return false;
                acquisitions++;
                return true;
            }
        }

        void acquisitionEnded() {
            synchronized (this) {
                if (acquisitions <= 0)
                    throw new IllegalStateException("Native acquisition ended without a start");
                acquisitions--;
            }
            releaseIfExited();
        }

        boolean stopped() {
            stopIfInactive();
            synchronized (this) {
                return stopped || released;
            }
        }

        private void stopIfInactive() {
            try {
                activeCheck.run();
            } catch (RuntimeException inactive) {
                // Logical cancellation is visible before asynchronous resource cleanup runs.
                cancel();
            }
        }

        /** CONFIGURED is the native HTTP start boundary; a cancelled acquire cannot cross it. */
        void configured(Channel value, Runnable forward) {
            channel(value);
            stopIfInactive();
            synchronized (this) {
                if (!stopped && !released && value.attr(OWNER).get() == this) {
                    forward.run();
                    return;
                }
            }
            closeOwnedChannel(value);
        }

        void channel(Channel value) {
            boolean close;
            synchronized (this) {
                if (released) return;
                // DNS may return several addresses. Netty can open another channel after a
                // failed connect even when HTTP replay is disabled. Retain every attempt.
                if (channels.add(value)) {
                    value.attr(OWNER).set(this);
                    value.closeFuture().addListener(closed);
                }
                close = stopped && !transportComplete;
            }
            if (close) closeOwnedChannel(value);
        }

        void transportComplete(Channel value) {
            synchronized (this) {
                if (released) return;
                if (!channels.contains(value))
                    throw new IllegalStateException("Native HTTP completion has no owned channel");
                transportComplete = true;
                completedChannel = value;
                // Runs on the channel event loop, before this connection can serve another request.
                value.attr(OWNER).compareAndSet(this, null);
            }
            releaseIfExited();
        }

        void requestPrepared(Channel value) {
            channel(value);
            stopIfInactive();
            synchronized (this) {
                if (stopped || released) throw new CancellationException();
                requestPrepared = true;
            }
            releaseIfExited();
        }

        void bodyComplete() {
            synchronized (this) {
                bodyTerminal = true;
            }
            releaseIfExited();
        }

        void bodyCancelled() {
            synchronized (this) {
                bodyTerminal = true;
            }
            cancel();
        }

        void failed() {
            bodyCancelled();
        }

        void cancel() {
            Channel[] owned;
            synchronized (this) {
                if (released) return;
                stopped = true;
                owned =
                        channels.stream()
                                .filter(value -> value != completedChannel)
                                .toArray(Channel[]::new);
            }
            for (Channel value : owned) closeOwnedChannel(value);
            releaseIfExited();
        }

        private void closeOwnedChannel(Channel value) {
            synchronized (this) {
                if (released || value == completedChannel || !closeRequested.add(value)) return;
            }
            Runnable close =
                    () -> {
                        // Check ownership on the event loop so a late cancellation cannot close a
                        // pooled channel which has already moved on to the next exchange.
                        if (value.attr(OWNER).get() == this) value.close();
                    };
            if (value.eventLoop().inEventLoop()) close.run();
            else {
                try {
                    value.eventLoop().execute(close);
                } catch (java.util.concurrent.RejectedExecutionException shutdown) {
                    // Keep ownership unless closeFuture itself proves shutdown has completed.
                    releaseIfExited();
                }
            }
        }

        private void channelClosed() {
            releaseIfExited();
        }

        private void releaseIfExited() {
            Channel[] owned;
            synchronized (this) {
                if (released) return;
                boolean allClosed =
                        channels.stream().allMatch(value -> value.closeFuture().isDone());
                boolean acquisitionExited = observedAcquisition && acquisitions == 0;
                boolean earlierAttemptsClosed =
                        channels.stream()
                                .filter(value -> value != completedChannel)
                                .allMatch(value -> value.closeFuture().isDone());
                boolean exited =
                        (!started && stopped)
                                || (transportComplete
                                        && bodyTerminal
                                        && earlierAttemptsClosed
                                        && (!observedAcquisition || acquisitionExited))
                                || (stopped
                                        && allClosed
                                        && (acquisitionExited
                                                || (!observedAcquisition && requestPrepared)));
                if (!exited) return;
                released = true;
                owned = channels.toArray(Channel[]::new);
            }
            for (Channel value : owned) {
                value.closeFuture().removeListener(closed);
                value.attr(OWNER).compareAndSet(this, null);
            }
            ticket.physicalExit();
        }
    }
}
