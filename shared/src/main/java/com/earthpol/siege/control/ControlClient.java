package com.earthpol.siege.control;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/** Blocking transport: call only from a component's I/O executor, never a Minecraft scheduler. */
public final class ControlClient {
    // Siege views include both declaration-time and refreshed Towny context, plus listed history.
    private static final int MAX_RESPONSE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_CONTROL_ATTEMPTS = 8;
    private final URI base;
    private final String token;
    private final HttpClient client;

    public ControlClient(URI base, String token) {
        if (base == null || base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                || base.getFragment() != null || !(base.getScheme().equals("http") || base.getScheme().equals("https")))
            throw new IllegalArgumentException("Use an HTTP(S) coordinator base URI without credentials/query");
        if (token == null || token.length() < 32 || token.chars().anyMatch(Character::isWhitespace))
            throw new IllegalArgumentException("Coordinator credential must contain at least 32 nonwhitespace characters");
        this.base = URI.create(base.toString().endsWith("/") ? base.toString() : base + "/");
        this.token = token;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public Protocol.Response call(Protocol.Request request) throws IOException, InterruptedException {
        if (isChat(request)) return chatCall(request);
        return call(request, Duration.ofSeconds(30), true);
    }

    /** Short-lived chat exchanges belong on their own I/O executor, never a Minecraft scheduler. */
    public Protocol.Response chatCall(Protocol.Request request) throws IOException, InterruptedException {
        if (!isChat(request))
            throw new IllegalArgumentException("Chat transport only accepts chat exchange requests");
        return call(request, Duration.ofSeconds(2), false);
    }

    private Protocol.Response call(Protocol.Request request, Duration timeout, boolean retryBusy)
            throws IOException, InterruptedException {
        // Retries must retain the command identity and exact payload, including mutable JSON values.
        String serialized = Protocol.JSON.toJson(request);
        long started = System.nanoTime();
        for (int attempt = 0; ; attempt++) {
            long remaining = timeout.toNanos() - (System.nanoTime() - started);
            if (remaining <= 0) throw new IOException("Coordinator retry budget exhausted");
            var response = client.send(builder("v1/control").timeout(Duration.ofNanos(remaining))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(serialized, StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            long retryDelay = -1;
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    if (retryBusy && response.statusCode() == 503 && attempt + 1 < MAX_CONTROL_ATTEMPTS)
                        retryDelay = retryDelayMillis(response.headers().firstValue("Retry-After").orElse(null), attempt);
                    if (retryDelay < 0) throw new IOException("Coordinator HTTP status " + response.statusCode());
                } else {
                    byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
                    if (bytes.length > MAX_RESPONSE_BYTES) throw new IOException("Coordinator response exceeds limit");
                    try {
                        Protocol.Response result = Protocol.JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), Protocol.Response.class);
                        if (result == null || result.code() == null || result.message() == null || result.data() == null)
                            throw new IOException("Invalid coordinator response");
                        return result;
                    } catch (com.google.gson.JsonParseException | IllegalStateException exception) {
                        throw new IOException("Invalid coordinator response", exception);
                    }
                }
            }
            // Release the rejected response before backing off; no scheduler or connection is held.
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Coordinator retry interrupted");
            remaining = timeout.toNanos() - (System.nanoTime() - started);
            if (remaining <= Duration.ofMillis(retryDelay).toNanos())
                throw new IOException("Coordinator HTTP status 503 (retry budget exhausted)");
            Thread.sleep(retryDelay);
        }
    }

    private static boolean isChat(Protocol.Request request) {
        return "CHAT_WORKER_EXCHANGE".equals(request.type()) || "CHAT_TOWNY_EXCHANGE".equals(request.type());
    }

    private static long retryDelayMillis(String retryAfter, int attempt) {
        if (retryAfter == null || !retryAfter.matches("[0-9]+")) return -1;
        try {
            long seconds = Long.parseLong(retryAfter);
            return seconds == 0 ? Math.min(1_000, 100L << attempt) : 1_000;
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    public void upload(Path artifact, String sha256) throws IOException, InterruptedException {
        hash(sha256);
        if (!Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Snapshot artifact is not a regular file");
        var response = client.send(builder("v1/artifacts/" + sha256).timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofFile(artifact)).build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream ignored = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new IOException("Artifact upload HTTP status " + response.statusCode());
        }
    }

    /** The descriptor's exact byte length is both a transfer limit and a validation requirement. */
    public void download(String sha256, Path destination, long expectedBytes) throws IOException, InterruptedException {
        hash(sha256);
        if (expectedBytes <= 0) throw new IOException("Snapshot byte length must be positive");
        Path target = destination.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) throw new IOException("Snapshot destination needs a parent directory");
        rejectLinks(parent);
        Files.createDirectories(parent);
        rejectLinks(parent);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != expectedBytes
                    || !sha256(target).equals(sha256)) throw new IOException("Existing artifact does not match its immutable identity");
            return;
        }
        var response = client.send(builder("v1/artifacts/" + sha256).timeout(Duration.ofMinutes(3)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        Path temporary = parent.resolve("." + target.getFileName() + ".download-" + UUID.randomUUID());
        try (InputStream input = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Artifact download HTTP status " + response.statusCode());
            MessageDigest digest = digest();
            long length = 0;
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[64 * 1024];
                for (int read; (read = input.read(buffer)) != -1;) {
                    length = Math.addExact(length, read);
                    if (length > expectedBytes) throw new IOException("Snapshot artifact exceeds declared byte length");
                    digest.update(buffer, 0, read);
                    ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, read);
                    while (bytes.hasRemaining()) output.write(bytes);
                }
                output.force(true);
            }
            if (length != expectedBytes || !HexFormat.of().formatHex(digest.digest()).equals(sha256))
                throw new IOException("Snapshot artifact failed byte length/hash validation");
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private HttpRequest.Builder builder(String relative) {
        return HttpRequest.newBuilder(base.resolve(relative)).header("Authorization", "Bearer " + token);
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024];
            for (int read; (read = input.read(buffer)) != -1;) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void rejectLinks(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(current) || Files.readAttributes(current,
                    java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther()))
                throw new IOException("Artifact destination contains a file link");
        }
    }

    private static void hash(String value) { if (value == null || !value.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid SHA-256 identity"); }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
}
