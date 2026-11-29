package com.earthpol.siege.coordinator;

import com.earthpol.siege.chat.ChatProtocol;
import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CoordinatorHttpExecutorTest {
    private static final String TOKEN = "towny-http-executor-test-token-0000000000";
    @TempDir Path directory;

    @Test void httpWorkersAreBoundedPlatformThreadsThatCannotBeVirtualThreadCarriers() throws Exception {
        try (var executor = CoordinatorServer.newHttpExecutor()) {
            assertEquals(16, executor.getCorePoolSize());
            assertEquals(16, executor.getMaximumPoolSize());
            assertEquals(128, executor.getQueue().remainingCapacity());
            assertInstanceOf(ThreadPoolExecutor.AbortPolicy.class, executor.getRejectedExecutionHandler());
            Thread worker = executor.submit(Thread::currentThread).get(1, TimeUnit.SECONDS);
            assertFalse(worker.isVirtual()); assertTrue(worker.isDaemon());
            assertTrue(worker.getName().startsWith("siege-coordinator-http-"));
        }
    }

    @Test void chatHttpRemainsResponsiveWhileAControlRequestWaitsForTheDurableStateMonitor() throws Exception {
        Path towny = Files.writeString(directory.resolve("towny.token"), TOKEN);
        Path worker = Files.writeString(directory.resolve("worker.token"), "worker-http-executor-test-token-0000000000");
        var config = new CoordinatorConfig("127.0.0.1", 0, directory.resolve("data"), 1024,
                new CoordinatorConfig.TokenReference(null, towny.toString()), List.of(new CoordinatorConfig.Worker("worker", "region",
                new CoordinatorConfig.TokenReference(null, worker.toString()))));
        try (var server = new CoordinatorServer(config)) {
            server.start();
            var client = new ControlClient(URI.create("http://127.0.0.1:" + server.address().getPort() + "/"), TOKEN);
            var field = CoordinatorServer.class.getDeclaredField("state"); field.setAccessible(true);
            Object state = field.get(server);
            var held = new CountDownLatch(1); var release = new CountDownLatch(1);
            Thread blocker = Thread.ofPlatform().daemon().start(() -> {
                synchronized (state) {
                    held.countDown();
                    try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            });
            assertTrue(held.await(1, TimeUnit.SECONDS));
            CompletableFuture<Protocol.Response> control = CompletableFuture.supplyAsync(() -> {
                try { return client.call(request("LIST", null)); }
                catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
            });
            try {
                var reply = client.chatCall(request(ChatProtocol.TOWNY_EXCHANGE, new ChatProtocol.TownyExchange(List.of(), List.of())));
                assertTrue(reply.accepted(), reply.message());
                assertFalse(control.isDone(), "Durable control remains held while chat already completed");
            } finally { release.countDown(); blocker.join(1000); }
            assertTrue(control.get(2, TimeUnit.SECONDS).accepted());
        }
    }

    private static Protocol.Request request(String type, Object body) {
        return Protocol.request(UUID.randomUUID(), type, null, -1, Protocol.Actor.system("http-executor-test"), body);
    }
}
