package dev.ledgerpay.support;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

public final class StubHttpServer implements AutoCloseable {

    private final HttpServer server;
    private final CopyOnWriteArrayList<ReceivedRequest> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger responseStatus = new AtomicInteger(200);

    public StubHttpServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/hooks", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                received.add(new ReceivedRequest(
                        body,
                        exchange.getRequestHeaders().getFirst("Ledgerpay-Signature"),
                        exchange.getRequestHeaders().getFirst("Content-Type")));
                byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(responseStatus.get(), response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            server.start();
        } catch (IOException exception) {
            throw new IllegalStateException("Could not start stub HTTP server", exception);
        }
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hooks";
    }

    public StubHttpServer respondWith(int status) {
        responseStatus.set(status);
        return this;
    }

    public java.util.List<ReceivedRequest> received() {
        return java.util.List.copyOf(received);
    }

    public boolean awaitCount(int expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (received.size() >= expected) {
                return true;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return received.size() >= expected;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public record ReceivedRequest(String body, String signature, String contentType) {
    }
}
