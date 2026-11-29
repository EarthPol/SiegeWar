package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/** Role-scoped HTTP control and immutable snapshot transport. */
public final class CoordinatorServer implements AutoCloseable {
    // Declaration-time claims and permissions for large towns can exceed 4 MiB of JSON.
    private static final int MAX_CONTROL_BYTES = 8 * 1024 * 1024;
    private final CoordinatorConfig config;
    private final ControlAuth auth;
    private final ArtifactStore artifacts;
    private final CoordinatorState state;
    private final ChatRelay chat;
    private final HttpServer server;
    private final ExecutorService executor;
    // Bound expensive metadata graphs through response completion; chat keeps its own HTTP capacity.
    final Semaphore durableRequests = new Semaphore(2, true);
    final Semaphore durableAdmissions = new Semaphore(6);
    final Semaphore metadataRequests = new Semaphore(1, true);
    final Semaphore metadataAdmissions = new Semaphore(4);
    private boolean closed;

    public CoordinatorServer(CoordinatorConfig config) throws IOException {
        this.config = config;
        this.auth = new ControlAuth(config);
        this.artifacts = new ArtifactStore(config.dataDirectory().resolve("artifacts"), config.maxArtifactBytes());
        this.state = new CoordinatorState(config, artifacts);
        this.chat = new ChatRelay(config, state::chatOwner);
        try {
            this.server = HttpServer.create(new InetSocketAddress(config.bindHost(), config.port()), 128);
        } catch (IOException | RuntimeException exception) {
            state.close();
            throw exception;
        }
        this.executor = newHttpExecutor();
        server.setExecutor(executor);
        server.createContext("/v1/control", this::control);
        server.createContext("/v1/artifacts/", this::artifact);
    }

    public void start() { server.start(); }
    public InetSocketAddress address() { return server.getAddress(); }

    /** Java 21 monitor-held durable I/O must not pin the carriers serving unrelated chat exchanges. */
    static ThreadPoolExecutor newHttpExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        return new ThreadPoolExecutor(16, 16, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(128), task -> {
            Thread thread = new Thread(task, "siege-coordinator-http-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    private void control(HttpExchange exchange) throws IOException {
        boolean admitted = false;
        boolean metadataAdmitted = false;
        try (exchange) {
            ControlAuth.Principal principal = authenticate(exchange);
            if (principal == null) return;
            if (!exchange.getRequestURI().getPath().equals("/v1/control")) {
                json(exchange, 404, Protocol.Response.error("NOT_FOUND", "Unknown endpoint", 0));
                return;
            }
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.getResponseHeaders().set("Allow", "POST");
                json(exchange, 405, Protocol.Response.error("METHOD", "Use POST", 0));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_CONTROL_BYTES + 1);
            if (body.length > MAX_CONTROL_BYTES) {
                json(exchange, 413, Protocol.Response.error("TOO_LARGE", "Control request exceeds its size limit", 0));
                return;
            }
            // Large requests acquire capacity before Gson expands their metadata into object graphs.
            if (body.length > 256 * 1024) {
                admitted = acquireDurableRequest();
                if (!admitted) { busy(exchange); return; }
            }
            Protocol.Request request;
            try {
                request = Protocol.JSON.fromJson(new String(body, StandardCharsets.UTF_8), Protocol.Request.class);
                if (request == null) throw new IllegalArgumentException("Missing request");
            } catch (JsonParseException | IllegalArgumentException exception) {
                json(exchange, 400, Protocol.Response.error("INVALID", "Malformed or incompatible control request", 0));
                return;
            }
            try {
                // Route and runtime acknowledgements read committed state with no large metadata graph.
                boolean chatRequest = request.type().startsWith("CHAT_");
                boolean fastRead = request.type().equals("CUSTODY_ROUTE") || request.type().equals("GET_RUNTIME")
                        || request.type().equals("GET_ADMISSION");
                boolean metadataRead = switch (request.type()) {
                    case "GET", "LIST", "POLL", "REGIONS" -> true;
                    default -> false;
                };
                if (admitted && (chatRequest || fastRead || metadataRead)) {
                    releaseDurableRequest();
                    admitted = false;
                }
                if (metadataRead) {
                    metadataAdmitted = acquireRequest(metadataAdmissions, metadataRequests);
                    if (!metadataAdmitted) { busy(exchange); return; }
                } else if (!chatRequest && !fastRead && !admitted) {
                    admitted = acquireDurableRequest();
                    if (!admitted) { busy(exchange); return; }
                }
                json(exchange, 200, chatRequest ? chat.handle(principal, request) : state.handle(principal, request));
            } catch (IOException exception) {
                json(exchange, 503, Protocol.Response.error("UNAVAILABLE", "Durable coordinator storage is unavailable", 0));
            }
        } finally {
            if (admitted) {
                releaseDurableRequest();
            }
            if (metadataAdmitted) {
                metadataRequests.release();
                metadataAdmissions.release();
            }
        }
    }

    private boolean acquireDurableRequest() {
        return acquireRequest(durableAdmissions, durableRequests);
    }

    private void releaseDurableRequest() {
        durableRequests.release();
        durableAdmissions.release();
    }

    private static boolean acquireRequest(Semaphore admissions, Semaphore executions) {
        if (!admissions.tryAcquire()) return false;
        boolean acquired = false;
        try {
            // Timed acquisition honors fairness, so background polls cannot overtake queued entry requests.
            acquired = executions.tryAcquire(10, TimeUnit.SECONDS);
            return acquired;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (!acquired) admissions.release();
        }
    }

    private static void busy(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Retry-After", "1");
        json(exchange, 503, Protocol.Response.error("UNAVAILABLE", "Coordinator is busy; retry the request", 0));
    }

    private void artifact(HttpExchange exchange) throws IOException {
        try (exchange) {
            ControlAuth.Principal principal = authenticate(exchange);
            if (principal == null) return;
            String path = exchange.getRequestURI().getPath();
            String hash = path.substring("/v1/artifacts/".length());
            if (!hash.matches("[a-f0-9]{64}")) {
                json(exchange, 400, Protocol.Response.error("INVALID", "Artifact identity must be a SHA-256 hash", 0));
                return;
            }
            try {
                switch (exchange.getRequestMethod()) {
                    case "PUT" -> {
                        if (principal.role() != ControlAuth.Role.TOWNY) {
                            json(exchange, 403, Protocol.Response.error("FORBIDDEN", "Only Towny may upload snapshots", 0));
                            return;
                        }
                        String length = exchange.getRequestHeaders().getFirst("Content-Length");
                        if (length != null) {
                            try {
                                if (Long.parseLong(length) > config.maxArtifactBytes()) {
                                    json(exchange, 413, Protocol.Response.error("TOO_LARGE", "Snapshot exceeds its size limit", 0));
                                    return;
                                }
                            } catch (NumberFormatException exception) {
                                json(exchange, 400, Protocol.Response.error("INVALID", "Invalid content length", 0));
                                return;
                            }
                        }
                        long bytes = artifacts.put(hash, exchange.getRequestBody());
                        json(exchange, 200, Protocol.Response.ok(0, java.util.Map.of("sha256", hash, "byteLength", bytes)));
                    }
                    case "GET" -> {
                        if (!state.mayDownload(principal, hash)) {
                            json(exchange, 403, Protocol.Response.error("FORBIDDEN", "Worker is not assigned this snapshot", 0));
                            return;
                        }
                        Path file = artifacts.require(hash);
                        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        exchange.getResponseHeaders().set("ETag", "\"" + hash + "\"");
                        exchange.sendResponseHeaders(200, Files.size(file));
                        try (var input = Files.newInputStream(file)) {
                            input.transferTo(exchange.getResponseBody());
                        }
                    }
                    default -> {
                        exchange.getResponseHeaders().set("Allow", "GET, PUT");
                        json(exchange, 405, Protocol.Response.error("METHOD", "Use GET or PUT", 0));
                    }
                }
            } catch (ArtifactStore.ArtifactException exception) {
                json(exchange, exception.status(), Protocol.Response.error("ARTIFACT", exception.getMessage(), 0));
            }
        }
    }

    private ControlAuth.Principal authenticate(HttpExchange exchange) throws IOException {
        var credentials = exchange.getRequestHeaders().get("Authorization");
        ControlAuth.Principal principal = credentials != null && credentials.size() == 1
                ? auth.authenticate(credentials.getFirst()).orElse(null) : null;
        if (principal == null) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            json(exchange, 401, Protocol.Response.error("UNAUTHORIZED", "A valid service credential is required", 0));
        }
        return principal;
    }

    private static void json(HttpExchange exchange, int status, Protocol.Response response) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, 0);
        var writer = new OutputStreamWriter(exchange.getResponseBody(), StandardCharsets.UTF_8);
        Protocol.JSON.toJson(response, writer);
        writer.flush();
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            server.stop(0);
            executor.close();
            state.close();
        }
    }
}
