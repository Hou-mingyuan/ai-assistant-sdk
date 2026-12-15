package com.aiassistant.service.llm;

import io.netty.channel.Channel;
import io.netty.resolver.AddressResolverGroup;
import java.net.ConnectException;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.netty.Connection;
import reactor.netty.ConnectionObserver;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.transport.TransportConfig;
import reactor.util.context.Context;

/**
 * Keeps the built-in pool/IO loops shared while observing each native HTTP/1.1 acquisition through
 * its actual success or audited terminal failure. Logical cancellation does not cancel this
 * observation: a cancelled subscriber's terminal signal cannot prove DNS, pool waiting or
 * multi-address connect has exited. Unknown failures conservatively retain the acquisition ticket.
 */
final class NativeChatConnectionProvider implements ConnectionProvider {
    private final ConnectionProvider delegate;

    NativeChatConnectionProvider(ConnectionProvider delegate) {
        this.delegate = delegate;
    }

    @Override
    public Mono<? extends Connection> acquire(
            TransportConfig config,
            ConnectionObserver observer,
            Supplier<? extends SocketAddress> address,
            AddressResolverGroup<?> resolver) {
        var exchange = NativeChatHttpConnector.current(observer.currentContext());
        if (exchange == null) return delegate.acquire(config, observer, address, resolver);
        return Mono.create(
                sink -> {
                    if (!exchange.beginAcquisition()) {
                        sink.error(new CancellationException());
                        return;
                    }
                    var acquisition = new Acquisition(exchange, sink);
                    var guarded =
                            new ConnectionObserver() {
                                @Override
                                public Context currentContext() {
                                    return observer.currentContext();
                                }

                                @Override
                                public void onStateChange(Connection connection, State state) {
                                    if (state == State.CONFIGURED) {
                                        exchange.configured(
                                                connection.channel(),
                                                () -> observer.onStateChange(connection, state));
                                    } else {
                                        if (state == State.ACQUIRED)
                                            exchange.channel(connection.channel());
                                        observer.onStateChange(connection, state);
                                    }
                                }

                                @Override
                                public void onUncaughtException(
                                        Connection connection, Throwable failure) {
                                    exchange.failed();
                                    observer.onUncaughtException(connection, failure);
                                }
                            };
                    try {
                        // Deliberately no sink.onCancel(subscription::cancel). Its natural terminal
                        // signal, plus this exchange's channel close futures, is the exit receipt.
                        delegate.acquire(config, guarded, address, resolver).subscribe(acquisition);
                    } catch (RuntimeException | Error failure) {
                        acquisition.onError(failure);
                    }
                });
    }

    private static final class Acquisition implements CoreSubscriber<Connection> {
        private final NativeChatHttpConnector.Exchange exchange;
        private final MonoSink<Connection> sink;
        private final Context context;
        private final AtomicBoolean ended = new AtomicBoolean();

        Acquisition(NativeChatHttpConnector.Exchange exchange, MonoSink<Connection> sink) {
            this.exchange = exchange;
            this.sink = sink;
            this.context = Context.of(sink.contextView());
        }

        @Override
        public Context currentContext() {
            return context;
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(Connection connection) {
            exchange.channel(connection.channel());
            end(true);
            if (exchange.stopped()) {
                exchange.cancel();
                sink.success();
            } else {
                // HttpClientConnect stores this value as its cancellation Disposable. Passing the
                // pooled connection itself could return it to the pool before CONFIGURED is gated.
                // Only the observer receives the original operations object used to start HTTP.
                sink.success(new CancellationConnection(connection.channel(), exchange));
            }
        }

        @Override
        public void onError(Throwable failure) {
            exchange.failed();
            // Only the audited standard-pool/TransportConnector terminal failures earn exit
            // credit. Pool timer/shutdown and scheduling/hook errors can precede late allocation
            // or hide an already-borrowed connection; arbitrary onError is not an exit receipt.
            end(definiteAcquisitionFailure(failure));
            sink.error(failure);
        }

        private static boolean definiteAcquisitionFailure(Throwable failure) {
            return failure instanceof UnknownHostException
                    || failure instanceof ConnectException
                    || failure instanceof ClosedChannelException
                    || failure.getClass()
                            .getName()
                            .equals(
                                    "reactor.netty.internal.shaded.reactor.pool.PoolAcquirePendingLimitException");
        }

        @Override
        public void onComplete() {
            if (!ended.get()) {
                exchange.failed();
                end(false);
                sink.error(new IllegalStateException("Native pool completed without a connection"));
            }
        }

        private void end(boolean definiteExit) {
            if (ended.compareAndSet(false, true) && definiteExit) exchange.acquisitionEnded();
        }
    }

    private record CancellationConnection(
            Channel channel, NativeChatHttpConnector.Exchange exchange) implements Connection {
        @Override
        public void dispose() {
            exchange.cancel();
        }

        @Override
        public boolean isDisposed() {
            return exchange.stopped() || !channel.isActive();
        }
    }

    @Override
    public void disposeWhen(SocketAddress address) {
        delegate.disposeWhen(address);
    }

    @Override
    public Mono<Void> disposeLater() {
        return delegate.disposeLater();
    }

    @Override
    public boolean isDisposed() {
        return delegate.isDisposed();
    }

    @Override
    public int maxConnections() {
        return delegate.maxConnections();
    }

    @Override
    public Map<SocketAddress, Integer> maxConnectionsPerHost() {
        return delegate.maxConnectionsPerHost();
    }

    @Override
    public String name() {
        return delegate.name();
    }
}
