package com.earthpol.siege.control;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.Arrays;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ControlClientTest {
    @TempDir Path directory;
    private static final String TOKEN = "test-credential-not-a-real-secret-000000000";

    @Test void busyCoordinatorRetriesTheExactSerializedCommand() throws Exception {
        var request = Protocol.request(UUID.randomUUID(), "ENTER", UUID.randomUUID(), 7,
                Protocol.Actor.system("test"), null);
        request.payload().addProperty("value", "original");
        String serialized = Protocol.JSON.toJson(request);
        var received = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/control", exchange -> {
            try (exchange) {
                received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (received.size() == 1) {
                    request.payload().addProperty("value", "changed after first attempt");
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    byte[] body = Protocol.JSON.toJson(Protocol.Response.ok(8, null)).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try {
            assertTrue(client(server).call(request).accepted());
            assertEquals(2, received.size());
            for (String body : received) {
                assertEquals(serialized, body);
                assertEquals(request.commandId(), Protocol.JSON.fromJson(body, Protocol.Request.class).commandId());
            }
        } finally { server.stop(0); }
    }

    @Test void busyCoordinatorStopsAfterEightAttempts() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/control", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                attempts.incrementAndGet();
                exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.sendResponseHeaders(503, -1);
            }
        });
        server.start();
        try {
            var request = Protocol.request(UUID.randomUUID(), "LIST", null, -1, Protocol.Actor.system("test"), null);
            assertEquals("Coordinator HTTP status 503",
                    assertThrows(java.io.IOException.class, () -> client(server).call(request)).getMessage());
            assertEquals(8, attempts.get());
        } finally { server.stop(0); }
    }

    @Test void unmarkedBusyUnauthorizedAndInvalidResponsesAreNotRetried() throws Exception {
        assertSingleAttempt(503, null, "busy", false);
        assertSingleAttempt(503, "invalid", "busy", false);
        assertSingleAttempt(401, "1", "unauthorized", false);
        assertSingleAttempt(200, "1", "invalid JSON", false);
    }

    @Test void chatDoesNotRetryBusyCoordinator() throws Exception {
        assertSingleAttempt(503, "1", "busy", true);
    }

    private static void assertSingleAttempt(int status, String retryAfter, String body, boolean chat) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/control", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                attempts.incrementAndGet();
                if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var request = Protocol.request(UUID.randomUUID(), chat ? "CHAT_TOWNY_EXCHANGE" : "LIST", null, -1,
                    Protocol.Actor.system("test"), null);
            ControlClient client = client(server);
            assertThrows(java.io.IOException.class, () -> {
                if (chat) client.chatCall(request);
                else client.call(request);
            });
            assertEquals(1, attempts.get());
            if (chat) {
                assertThrows(java.io.IOException.class, () -> client.call(request));
                assertEquals(2, attempts.get(), "General calls must not enable retries for chat either");
            }
        } finally { server.stop(0); }
    }

    @Test void acceptsLargeResponsesThroughThirtyTwoMiBAndRejectsOneByteMore() throws Exception {
        int limit = 32 * 1024 * 1024;
        AtomicInteger length = new AtomicInteger(10 * 1024 * 1024);
        byte[] response = Protocol.JSON.toJson(Protocol.Response.ok(7, null)).getBytes(StandardCharsets.UTF_8);
        byte[] padding = new byte[8192];
        Arrays.fill(padding, (byte) ' ');
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/control", exchange -> {
            try (exchange) {
                assertEquals("Bearer " + TOKEN, exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                int size = length.get();
                exchange.sendResponseHeaders(200, size);
                var output = exchange.getResponseBody();
                output.write(response);
                for (int remaining = size - response.length; remaining > 0;) {
                    int next = Math.min(remaining, padding.length);
                    output.write(padding, 0, next);
                    remaining -= next;
                }
            }
        });
        server.start();
        try {
            var request = Protocol.request(UUID.randomUUID(), "LIST", null, -1, Protocol.Actor.system("test"), null);
            ControlClient client = client(server);
            assertTrue(client.call(request).accepted(), "Large siege views exceed the former four MiB limit");
            length.set(limit);
            assertTrue(client.call(request).accepted(), "The exact bound remains valid");
            length.set(limit + 1);
            assertEquals("Coordinator response exceeds limit",
                    assertThrows(java.io.IOException.class, () -> client.call(request)).getMessage());
        } finally { server.stop(0); }
    }

    @Test void canonicalIdentitySurvivesObjectKeyReordering() {
        JsonObject first = Protocol.JSON.fromJson("{\"a\":1,\"nested\":{\"x\":2,\"y\":3}}", JsonObject.class);
        JsonObject second = Protocol.JSON.fromJson("{\"nested\":{\"y\":3,\"x\":2},\"a\":1}", JsonObject.class);
        assertEquals(Protocol.fingerprint(first), Protocol.fingerprint(second));
        second.addProperty("a", 2);
        assertNotEquals(Protocol.fingerprint(first), Protocol.fingerprint(second));
    }

    @Test void sendsAuthenticatedControlRequestsAndValidatesArtifactDownload() throws Exception {
        byte[] artifact = "an immutable captured structure".getBytes(StandardCharsets.UTF_8);
        Path source = directory.resolve("source.nbt");
        Files.write(source, artifact);
        String hash = ControlClient.sha256(source);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/control", exchange -> {
            assertEquals("Bearer " + TOKEN, exchange.getRequestHeaders().getFirst("Authorization"));
            Protocol.Request request = Protocol.JSON.fromJson(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Protocol.Request.class);
            var value = request.type().equals("DENY") ? Protocol.Response.error("FORBIDDEN", "Policy denied", 7)
                    : Protocol.Response.ok(7, request.actor());
            byte[] response = Protocol.JSON.toJson(value).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.createContext("/v1/artifacts/" + hash, exchange -> {
            assertEquals("Bearer " + TOKEN, exchange.getRequestHeaders().getFirst("Authorization"));
            if (exchange.getRequestMethod().equals("PUT")) {
                assertArrayEquals(artifact, exchange.getRequestBody().readAllBytes());
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            } else {
                exchange.sendResponseHeaders(200, artifact.length);
                try (var output = exchange.getResponseBody()) { output.write(artifact); }
            }
        });
        server.start();
        try {
            ControlClient client = client(server);
            var actor = new Protocol.Actor("operator", true);
            var response = client.call(Protocol.request(UUID.randomUUID(), "LIST", null, -1, actor, null));
            assertTrue(response.accepted());
            assertEquals(7, response.revision());
            assertEquals(actor, Protocol.read(response, Protocol.Actor.class));
            var denied = client.call(Protocol.request(UUID.randomUUID(), "DENY", null, -1, actor, null));
            assertFalse(denied.accepted());
            assertEquals("FORBIDDEN", denied.code());
            assertTrue(denied.data().isJsonNull());
            client.upload(source, hash);
            Path target = directory.resolve("download.nbt");
            client.download(hash, target, artifact.length);
            assertArrayEquals(artifact, Files.readAllBytes(target));
            client.download(hash, target, artifact.length);
        } finally { server.stop(0); }
    }

    @Test void badArtifactHashCannotPublishOrReplaceDestination() throws Exception {
        Path expected = directory.resolve("expected.nbt");
        Files.writeString(expected, "good");
        String hash = ControlClient.sha256(expected);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/artifacts/" + hash, exchange -> {
            exchange.sendResponseHeaders(200, 4);
            try (var output = exchange.getResponseBody()) { output.write("evil".getBytes(StandardCharsets.UTF_8)); }
        });
        server.start();
        try {
            Path target = directory.resolve("bad.nbt");
            assertThrows(java.io.IOException.class, () -> client(server).download(hash, target, 4));
            assertFalse(Files.exists(target));
            Files.writeString(target, "keep");
            assertThrows(java.io.IOException.class, () -> client(server).download(hash, target, 4));
            assertEquals("keep", Files.readString(target));
        } finally { server.stop(0); }
    }

    private static ControlClient client(HttpServer server) {
        return new ControlClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), TOKEN);
    }
}
