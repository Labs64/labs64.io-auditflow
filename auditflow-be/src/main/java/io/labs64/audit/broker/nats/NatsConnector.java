package io.labs64.audit.broker.nats;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import io.nats.client.ErrorListener;
import io.nats.client.Nats;
import io.nats.client.Options;

/**
 * The one NATS connection of a pod. Connects in the background and keeps trying, so an unreachable server
 * does not fail the startup (publishes answer 503 and {@code nats} is DOWN in the health until it is back).
 * After the first success the client library reconnects by itself, without limit, also when the server refuses
 * the credentials for a while (rotation).
 */
class NatsConnector implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(NatsConnector.class);
    private static final long MAX_BACKOFF_MILLIS = 30_000;

    private final Options options;
    private final ScheduledExecutorService connecting = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("nats-connect").daemon().factory());
    private final List<Runnable> onConnected = new CopyOnWriteArrayList<>();
    private final AtomicLong reconnects = new AtomicLong();
    private volatile Connection connection;
    private volatile boolean closing;

    /** @param base servers, authentication, TLS and timeouts; the connection behaviour is set here */
    NatsConnector(Options.Builder base) {
        this.options = base
                .maxReconnects(-1)
                .ignoreAuthErrorAbort()
                // Never hold a publish back for later: it would be stored after its caller was told it failed.
                .reconnectBufferSize(0)
                .connectionListener(this::connectionEvent)
                .errorListener(new Errors())
                .build();
    }

    void start() {
        connecting.execute(() -> connect(1_000));
    }

    /** Runs whenever the server may be another one, or have lost state: after each connect and reconnect. */
    void onConnected(Runnable action) {
        onConnected.add(action);
    }

    boolean isConnected() {
        Connection c = connection;
        return c != null && c.getStatus() == Connection.Status.CONNECTED;
    }

    long reconnects() {
        return reconnects.get();
    }

    /** @throws IllegalStateException when there is no connection right now */
    Connection connection() {
        Connection c = connection;
        if (c == null || c.getStatus() != Connection.Status.CONNECTED) {
            throw new IllegalStateException("not connected to NATS" + (c == null ? "" : " (" + c.getStatus() + ")"));
        }
        return c;
    }

    private void connect(long backoffMillis) {
        if (closing) {
            return;
        }
        try {
            connection = Nats.connect(options);
            onConnected.forEach(Runnable::run);
            logger.info("Connected to NATS server {} ({})", connection.getServerInfo().getServerName(), describe(connection));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            logger.warn("Cannot connect to NATS ({}); retrying in {} ms", e.getMessage(), backoffMillis);
            schedule(() -> connect(Math.min(MAX_BACKOFF_MILLIS, backoffMillis * 2)), backoffMillis);
        }
    }

    private void schedule(Runnable action, long delayMillis) {
        try {
            connecting.schedule(action, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // closing
        }
    }

    private void connectionEvent(Connection c, ConnectionListener.Events event) {
        switch (event) {
            case DISCONNECTED -> {
                if (!closing) {
                    logger.warn("Lost the NATS connection; reconnecting");
                }
            }
            case RECONNECTED -> {
                reconnects.incrementAndGet();
                logger.info("Reconnected to NATS server {}", describe(c));
                onConnected.forEach(Runnable::run);
            }
            case CLOSED -> {
                // Only we close it for good. An attempt of connect() that failed is closed too, but was never current.
                if (!closing && c == connection) {
                    logger.warn("The NATS connection was closed; connecting again");
                    schedule(() -> connect(1_000), 1_000);
                }
            }
            case LAME_DUCK -> logger.info("NATS server {} is shutting down; moving to another one", describe(c));
            default -> logger.debug("NATS: {}", event);
        }
    }

    /** host:port of the connected server. */
    static String describe(Connection c) {
        String url = c.getConnectedUrl();
        if (url == null) {
            return "-";
        }
        try {
            URI uri = URI.create(url);
            return uri.getHost() + ":" + uri.getPort();
        } catch (IllegalArgumentException e) {
            return "-";
        }
    }

    /** Sends what is still buffered (acks of the consumers, which stopped before) and disconnects. */
    @Override
    public void close() {
        closing = true;
        connecting.shutdownNow();
        Connection c = connection;
        if (c == null) {
            return;
        }
        try {
            if (c.getStatus() == Connection.Status.CONNECTED) {
                c.flush(Duration.ofSeconds(2));
            }
        } catch (Exception e) {
            logger.debug("Flush before closing the NATS connection failed: {}", e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            c.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Errors implements ErrorListener {

        @Override
        public void errorOccurred(Connection conn, String error) {
            logger.warn("NATS server reported: {}", error);
        }

        @Override
        public void exceptionOccurred(Connection conn, Exception e) {
            // Expected while a server is away, and the reconnect is logged anyway.
            logger.debug("NATS connection problem: {}", e.toString());
        }
    }
}
