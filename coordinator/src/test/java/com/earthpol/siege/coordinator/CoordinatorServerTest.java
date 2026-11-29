package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.towny.TownyContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CoordinatorServerTest {
    private static final String TOWNY_TOKEN = "towny-service-token-for-local-tests-0001";
    private static final String EU_TOKEN = "worker-eu-service-token-for-local-tests-0001";
    private static final String US_TOKEN = "worker-us-service-token-for-local-tests-0001";
    private static final Protocol.Actor ADMIN = new Protocol.Actor("administrator-test", true);
    private static final Protocol.Actor PLAYER = new Protocol.Actor("player-test", false);
    @TempDir Path directory;

    @Test
    void admissionCommitsBothGrantsOnceAndKeepsReplayAndRoleChecksAcrossRestart() throws Exception {
        CoordinatorConfig config = config();
        Protocol.Request admit;
        Protocol.Response receipt;
        UUID siege;
        try (Running running = start(config)) {
            Protocol.Definition definition = declare(running, true);
            siege = definition.siegeId();
            assertTrue(running.towny.call(request("REGION", siege, -1, ADMIN, new Protocol.RegionChoice("eu"))).accepted());
            var provision = poll(running.eu).getFirst();
            assertTrue(running.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(provision.commandId(), 1, true, null))).accepted());
            var engine = new SiegeEngine(new SiegeEngine.Spec(siege, definition.snapshot().snapshotId(), definition.rules()));
            assertTrue(running.eu.call(request("REPORT", siege, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()))).accepted());
            var battle = new SiegeEngine.BattlePlan(UUID.randomUUID(), 100, 200);
            assertTrue(running.towny.call(request("AUTHORIZE", siege, -1, ADMIN,
                    new Protocol.BattleAuthorization(battle, List.of()))).accepted());
            var authorization = poll(running.eu).getFirst();
            assertTrue(running.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(authorization.commandId(), 1, true, null))).accepted());
            UUID player = UUID.randomUUID();
            var prep = new SiegeEngine.Grant(UUID.randomUUID(), player, SiegeEngine.Side.ATTACKERS,
                    Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE), null, 0, 200);
            var fight = new SiegeEngine.Grant(UUID.randomUUID(), player, SiegeEngine.Side.ATTACKERS,
                    Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.FIGHT, SiegeEngine.Scope.CAPTURE), battle.battleId(), 100, 200);
            var unknown = new SiegeEngine.Grant(UUID.randomUUID(), player, SiegeEngine.Side.ATTACKERS,
                    fight.scopes(), UUID.randomUUID(), 100, 200);
            assertEquals("INVALID", running.towny.call(request("ADMIT", siege, -1, PLAYER,
                    new Protocol.Admission(List.of(prep, unknown), definition.context()))).code());
            assertTrue(poll(running.eu).isEmpty(), "Rejected second grant must not enqueue the first grant");
            long before = view(running.towny, siege).revision();
            admit = request("ADMIT", siege, before, PLAYER,
                    new Protocol.Admission(List.of(prep, fight), definition.context()));
            assertEquals("FORBIDDEN", running.eu.call(admit).code());
            receipt = running.towny.call(admit);
            assertTrue(receipt.accepted(), receipt.message());
            assertEquals(before + 1, receipt.revision(), "Both grants share one durable revision");
            assertEquals(Set.of("epoch", "lifecycle", "grantIds"), receipt.data().getAsJsonObject().keySet());
            assertEquals(new Protocol.AdmissionReceipt(1, Protocol.Lifecycle.READY, List.of(prep.grantId(), fight.grantId())),
                    Protocol.read(receipt, Protocol.AdmissionReceipt.class));
            assertEquals(receipt, running.towny.call(admit));
            var queued = poll(running.eu);
            assertEquals(1, queued.size());
            assertEquals("ADMIT", queued.getFirst().type());
            assertEquals(List.of(prep, fight), queued.getFirst().body(Protocol.Admission.class).grants());
            int receipts = storedLedger().getAsJsonObject("receipts").size();
            var probe = request("GET_ADMISSION", siege, -1, PLAYER, new Protocol.AdmissionQuery(admit.commandId(), 1));
            Protocol.Response pending = running.towny.call(probe);
            assertTrue(pending.accepted());
            assertEquals(new Protocol.AdmissionStatus(1, Protocol.Lifecycle.READY, false, false, null,
                    List.of(prep.grantId(), fight.grantId())), Protocol.read(pending, Protocol.AdmissionStatus.class));
            assertEquals(Set.of("epoch", "lifecycle", "acknowledged", "succeeded", "error", "grantIds"), pending.data().getAsJsonObject().keySet());
            assertFalse(Protocol.JSON.toJson(pending).contains("frozenContextProbe"));
            assertEquals("FORBIDDEN", running.eu.call(probe).code());
            assertEquals("FORBIDDEN", running.us.call(probe).code());
            assertEquals("STALE_ASSIGNMENT", running.towny.call(request("GET_ADMISSION", siege, -1, PLAYER,
                    new Protocol.AdmissionQuery(admit.commandId(), 2))).code());
            assertEquals("NOT_FOUND", running.towny.call(request("GET_ADMISSION", siege, -1, PLAYER,
                    new Protocol.AdmissionQuery(UUID.randomUUID(), 1))).code());
            assertEquals("INVALID", running.towny.call(request("GET_ADMISSION", siege, -1, PLAYER,
                    new Protocol.AdmissionQuery(provision.commandId(), 1))).code());
            assertEquals(receipts, storedLedger().getAsJsonObject("receipts").size(), "Admission polling must not persist reads");
        }
        try (Running restarted = start(config)) {
            assertEquals(receipt, restarted.towny.call(admit));
            assertEquals(1, poll(restarted.eu).size());
            assertEquals(receipt.revision(), view(restarted.towny, siege).revision());
            var probe = request("GET_ADMISSION", siege, -1, PLAYER, new Protocol.AdmissionQuery(admit.commandId(), 1));
            assertFalse(Protocol.read(restarted.towny.call(probe), Protocol.AdmissionStatus.class).acknowledged());
            assertFalse(restarted.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(admit.commandId(), 2, true, null))).accepted());
            assertFalse(Protocol.read(restarted.towny.call(probe), Protocol.AdmissionStatus.class).acknowledged());
            assertTrue(restarted.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(admit.commandId(), 1, true, null))).accepted());
            var committed = Protocol.read(restarted.towny.call(probe), Protocol.AdmissionStatus.class);
            assertTrue(committed.acknowledged());assertTrue(committed.succeeded());
            assertEquals(2, committed.grantIds().size());
            assertTrue(view(restarted.towny, siege).runtimeState().grants().isEmpty(),
                    "Positive durable ACK must be usable before the next worker report");
            var preparation = new SiegeEngine.Grant(UUID.randomUUID(), UUID.randomUUID(), SiegeEngine.Side.ATTACKERS,
                    Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE), null, 0, 200);
            var rejected = request("ADMIT", siege, -1, PLAYER, new Protocol.Admission(List.of(preparation), null));
            assertTrue(restarted.towny.call(rejected).accepted());
            assertTrue(restarted.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(rejected.commandId(), 1, false, "LOCAL_CHECKPOINT_FAILED"))).accepted());
            var failed = Protocol.read(restarted.towny.call(request("GET_ADMISSION", siege, -1, PLAYER,
                    new Protocol.AdmissionQuery(rejected.commandId(), 1))), Protocol.AdmissionStatus.class);
            assertTrue(failed.acknowledged());assertFalse(failed.succeeded());assertEquals("LOCAL_CHECKPOINT_FAILED", failed.error());
        }
    }

    @Test
    void migratesLegacyExpandedReceiptsAndPreservesExactCommandAndReportReplay() throws Exception {
        CoordinatorConfig config = config();
        Protocol.Request assigned;
        Protocol.Response assignmentReceipt;
        Protocol.Request reported;
        Protocol.Response legacyReportReceipt;
        UUID siege;
        try (Running running = start(config)) {
            Protocol.Definition definition = declare(running, true);
            siege = definition.siegeId();
            assigned = request("REGION", siege, -1, ADMIN, new Protocol.RegionChoice("eu"));
            assignmentReceipt = running.towny.call(assigned);
            var provision = poll(running.eu).getFirst();
            running.eu.call(request("ACK", siege, -1, PLAYER, new Protocol.WorkerAck(provision.commandId(), 1, true, null)));
            var engine = new SiegeEngine(new SiegeEngine.Spec(siege, definition.snapshot().snapshotId(), definition.rules()));
            reported = request("REPORT", siege, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()));
            Protocol.Response report = running.eu.call(reported);
            legacyReportReceipt = Protocol.Response.ok(report.revision(), view(running.towny, siege));
        }
        var legacy = storedLedger();
        for (var element : legacy.getAsJsonObject("receipts").asMap().values()) {
            var receipt = element.getAsJsonObject();
            var snapshot = Protocol.JSON.fromJson(receipt.get("response"), ResponseSnapshot.class);
            receipt.add("response", Protocol.JSON.toJsonTree(snapshot.response()));
        }
        legacy.getAsJsonObject("sieges").getAsJsonObject(siege.toString()).getAsJsonObject("lastReportReceipt")
                .add("response", Protocol.JSON.toJsonTree(legacyReportReceipt));
        byte[] payload = Protocol.JSON.toJson(legacy).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var envelope = new com.google.gson.JsonObject();
        envelope.addProperty("schemaVersion", 1);
        envelope.addProperty("recordId", "094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8");
        envelope.addProperty("checksum", java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload)));
        envelope.addProperty("payload", java.util.Base64.getEncoder().encodeToString(payload));
        Files.writeString(config.dataDirectory().resolve("ledger/094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8.json"), Protocol.JSON.toJson(envelope));
        try (Running restarted = start(config)) {
            var migrated = storedLedger();
            for (var element : migrated.getAsJsonObject("receipts").asMap().values())
                assertTrue(element.getAsJsonObject().getAsJsonObject("response").has("gzip"));
            assertTrue(migrated.getAsJsonObject("sieges").getAsJsonObject(siege.toString())
                    .getAsJsonObject("lastReportReceipt").getAsJsonObject("response").has("gzip"));
            assertEquals(assignmentReceipt, restarted.towny.call(assigned));
            assertEquals(legacyReportReceipt, restarted.eu.call(reported), "Existing full-view report receipts replay exactly");
        }
    }

    @Test
    void committedReadsAndRoutesRemainAvailableWhileWriterAndMutationCapacityAreHeld() throws Exception {
        CoordinatorConfig baseConfig = config();
        String proxyToken = "proxy-committed-read-token-for-local-tests-0001";
        Path proxySecret = Files.writeString(directory.resolve("committed-read-proxy.token"), proxyToken);
        CoordinatorConfig config = new CoordinatorConfig(baseConfig.bindHost(), baseConfig.port(),
                baseConfig.dataDirectory(), baseConfig.maxArtifactBytes(), baseConfig.townyToken(),
                baseConfig.workers(), new CoordinatorConfig.TokenReference(null, proxySecret.toString()), "towny");
        try (Running running = start(config)) {
            Protocol.Definition definition = declare(running, true);
            UUID siege = definition.siegeId();
            assertTrue(running.towny.call(request("REGION", siege, -1, ADMIN, new Protocol.RegionChoice("eu"))).accepted());
            assertTrue(running.towny.call(request("CUSTODY_CAPABILITY", null, -1, PLAYER,
                    new Custody.Capability("paper-items-v1", "1.21.8", 4440, List.of("paper-core"), true,
                            System.currentTimeMillis() + 90_000))).accepted());
            int receipts = storedLedger().getAsJsonObject("receipts").size();
            Path custodyFile = config.dataDirectory().resolve("custody/17086d90-f419-43d9-b296-9f023edbf762.json");
            byte[] custodyBefore = Files.readAllBytes(custodyFile);
            var stateField = CoordinatorServer.class.getDeclaredField("state");
            assertTrue(stateField.trySetAccessible());
            Object writerMonitor = stateField.get(running.server);
            HttpClient http = HttpClient.newHttpClient();
            var player = new Custody.Player(UUID.randomUUID());
            running.server.durableAdmissions.acquire(6);
            running.server.durableRequests.acquire(2);
            try {
                synchronized (writerMonitor) {
                    for (String type : List.of("GET", "GET_RUNTIME", "LIST", "REGIONS")) {
                        assertTrue(httpQuery(http, running, TOWNY_TOKEN, request(type, siege, -1, PLAYER, null)).accepted(), type);
                    }
                    assertTrue(httpQuery(http, running, EU_TOKEN, request("POLL", null, -1, PLAYER, null)).accepted());
                    assertEquals("FORBIDDEN", httpQuery(http, running, US_TOKEN, request("GET_RUNTIME", siege, -1, PLAYER, null)).code());
                    assertEquals("FORBIDDEN", httpQuery(http, running, proxyToken, request("GET_RUNTIME", siege, -1, ADMIN, null)).code());
                    assertEquals("FORBIDDEN", httpQuery(http, running, TOWNY_TOKEN, request("POLL", null, -1, PLAYER, null)).code());
                    assertEquals("FORBIDDEN", httpQuery(http, running, US_TOKEN, request("REGIONS", null, -1, PLAYER, null)).code());

                    running.server.metadataAdmissions.acquire(4);
                    running.server.metadataRequests.acquire();
                    try {
                        assertTrue(httpQuery(http, running, TOWNY_TOKEN, request("GET_RUNTIME", siege, -1, PLAYER, null)).accepted());
                        assertEquals("NOT_FOUND", httpQuery(http, running, TOWNY_TOKEN, request("GET_ADMISSION", siege, -1,
                                PLAYER, new Protocol.AdmissionQuery(UUID.randomUUID(), 1))).code());
                        Protocol.Response route = httpQuery(http, running, proxyToken, request("CUSTODY_ROUTE", null, -1, PLAYER, player));
                        assertTrue(route.accepted());
                        assertTrue(Protocol.read(route, Custody.Route.class).allowed());
                        assertTrue(httpQuery(http, running, TOWNY_TOKEN, request("CUSTODY_ROUTE", null, -1, PLAYER, player)).accepted());
                        assertEquals("FORBIDDEN", httpQuery(http, running, EU_TOKEN, request("CUSTODY_ROUTE", null, -1, PLAYER, player)).code());
                        assertTrue(httpQuery(http, running, TOWNY_TOKEN, request("CHAT_UNKNOWN", null, -1, PLAYER, null)).code().equals("INVALID"));
                    } finally {
                        running.server.metadataRequests.release();
                        running.server.metadataAdmissions.release(4);
                    }
                }
            } finally {
                running.server.durableRequests.release(2);
                running.server.durableAdmissions.release(6);
            }
            assertEquals(receipts, storedLedger().getAsJsonObject("receipts").size(), "Queries must not retain command receipts");
            assertArrayEquals(custodyBefore, Files.readAllBytes(custodyFile), "Route queries must not rewrite custody");
            assertEquals(2, running.server.durableRequests.availablePermits());
            assertEquals(6, running.server.durableAdmissions.availablePermits());
            assertEquals(1, running.server.metadataRequests.availablePermits());
            assertEquals(4, running.server.metadataAdmissions.availablePermits());
        }
    }

    @Test
    void runtimeQueryOmitsBothTownyGraphsAndRetainsGetVisibilityWithoutReceipts() throws Exception {
        CoordinatorConfig baseConfig = config();
        String proxyToken = "proxy-runtime-query-token-for-local-tests-0001";
        Path proxySecret = Files.writeString(directory.resolve("runtime-proxy.token"), proxyToken);
        CoordinatorConfig config = new CoordinatorConfig(baseConfig.bindHost(), baseConfig.port(),
                baseConfig.dataDirectory(), baseConfig.maxArtifactBytes(), baseConfig.townyToken(),
                baseConfig.workers(), new CoordinatorConfig.TokenReference(null, proxySecret.toString()), "towny");
        try (Running running = start(config)) {
            Protocol.Definition definition = declare(running, true);
            UUID siege = definition.siegeId();
            TownyContext.Projection frozen = definition.context();
            TownyContext.Projection current = new TownyContext.Projection(siege, 2, 1, frozen.claims(),
                    frozen.towns(), frozen.nations(), frozen.residents(), frozen.settings(),
                    Map.of("currentContextProbe", "current-towny-graph"));
            assertTrue(running.towny.call(request("CONTEXT", siege, view(running.towny, siege).revision(), PLAYER, current)).accepted());
            Protocol.SiegeView complete = view(running.towny, siege);
            assertEquals(frozen, complete.definition().context());
            assertEquals(current, complete.context());

            Protocol.Response declared = running.towny.call(request("GET_RUNTIME", siege, -1, PLAYER, null));
            assertTrue(declared.accepted());
            assertEquals(new Protocol.RuntimeView(0, Protocol.Lifecycle.DECLARED, null), Protocol.read(declared, Protocol.RuntimeView.class));
            assertEquals("FORBIDDEN", running.eu.call(request("GET_RUNTIME", siege, -1, PLAYER, null)).code());
            assertTrue(running.towny.call(request("REGION", siege, -1, ADMIN, new Protocol.RegionChoice("eu"))).accepted());
            Protocol.WorkerCommand provision = poll(running.eu).getFirst();
            assertTrue(running.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(provision.commandId(), 1, true, null))).accepted());
            SiegeEngine engine = new SiegeEngine(new SiegeEngine.Spec(siege, definition.snapshot().snapshotId(), definition.rules()));
            assertTrue(running.eu.call(request("REPORT", siege, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()))).accepted());

            int receipts = storedLedger().getAsJsonObject("receipts").size();
            Protocol.Response response = running.towny.call(request("GET_RUNTIME", siege, -1, PLAYER, null));
            assertTrue(response.accepted());
            assertEquals(Set.of("epoch", "lifecycle", "runtimeState"), response.data().getAsJsonObject().keySet());
            assertEquals(new Protocol.RuntimeView(1, Protocol.Lifecycle.READY, engine.snapshot()), Protocol.read(response, Protocol.RuntimeView.class));
            assertEquals(response, running.eu.call(request("GET_RUNTIME", siege, -1, PLAYER, null)));
            String wire = Protocol.JSON.toJson(response);
            assertFalse(wire.contains("frozenContextProbe"));
            assertFalse(wire.contains("currentContextProbe"));
            for (String query : List.of("GET", "GET_RUNTIME")) {
                assertEquals("FORBIDDEN", running.us.call(request(query, siege, -1, PLAYER, null)).code());
                assertEquals("FORBIDDEN", new ControlClient(running.base, proxyToken).call(request(query, siege, -1, ADMIN, null)).code());
                assertEquals("NOT_FOUND", running.towny.call(request(query, UUID.randomUUID(), -1, PLAYER, null)).code());
            }
            assertEquals(receipts, storedLedger().getAsJsonObject("receipts").size());
        }
    }

    @Test
    void rejectsExcessMetadataWorkWithoutBlockingChatAndReleasesCapacity() throws Exception {
        try (Running running = start(config())) {
            running.server.durableAdmissions.acquire(6);
            running.server.metadataAdmissions.acquire(4);
            try {
                var http = HttpClient.newHttpClient();
                var endpoint = running.base.resolve("v1/control");
                for (int bytes : List.of(0, 300 * 1024)) {
                    var query = request("REGIONS", null, -1, PLAYER, Map.of("metadata", "x".repeat(bytes)));
                    var response = http.send(HttpRequest.newBuilder(endpoint)
                            .header("Authorization", "Bearer " + TOWNY_TOKEN)
                            .POST(HttpRequest.BodyPublishers.ofString(Protocol.JSON.toJson(query))).build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(503, response.statusCode());
                    assertEquals("1", response.headers().firstValue("Retry-After").orElseThrow());
                }
                var chat = request("CHAT_UNKNOWN", null, -1, PLAYER, null);
                var response = http.send(HttpRequest.newBuilder(endpoint)
                        .header("Authorization", "Bearer " + TOWNY_TOKEN)
                        .POST(HttpRequest.BodyPublishers.ofString(Protocol.JSON.toJson(chat))).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), "Small chat requests retain independent capacity");
            } finally {
                running.server.durableAdmissions.release(6);
                running.server.metadataAdmissions.release(4);
            }
            assertTrue(running.towny.call(request("REGIONS", null, -1, PLAYER, null)).accepted());
            assertEquals(2, running.server.durableRequests.availablePermits());
            assertEquals(6, running.server.durableAdmissions.availablePermits());
            assertEquals(1, running.server.metadataRequests.availablePermits());
            assertEquals(4, running.server.metadataAdmissions.availablePermits());
        }
    }

    @Test
    void queuesPlayerQueriesUntilMetadataCapacityIsAvailable() throws Exception {
        try (Running running = start(config())) {
            running.server.metadataRequests.acquire();
            var http = HttpClient.newHttpClient();
            var query = request("REGIONS", null, -1, PLAYER, null);
            var response = http.sendAsync(HttpRequest.newBuilder(running.base.resolve("v1/control"))
                    .header("Authorization", "Bearer " + TOWNY_TOKEN)
                    .POST(HttpRequest.BodyPublishers.ofString(Protocol.JSON.toJson(query))).build(),
                    HttpResponse.BodyHandlers.ofString());
            try {
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> response.get(150, java.util.concurrent.TimeUnit.MILLISECONDS));
                assertEquals(2, running.server.durableRequests.availablePermits(), "Queued metadata must not occupy mutation capacity");
                assertEquals(6, running.server.durableAdmissions.availablePermits());
            } finally {
                running.server.metadataRequests.release();
            }
            var completed = response.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(200, completed.statusCode());
            assertTrue(Protocol.JSON.fromJson(completed.body(), Protocol.Response.class).accepted());
            assertEquals(2, running.server.durableRequests.availablePermits());
            assertEquals(6, running.server.durableAdmissions.availablePermits());
            assertEquals(1, running.server.metadataRequests.availablePermits());
            assertEquals(4, running.server.metadataAdmissions.availablePermits());
        }
    }

    @Test
    void failedDurableAuthorizationDoesNotMutateCommittedBattleOrQueue() throws Exception {
        try (Running running = start(config())) {
            Protocol.Definition definition = declare(running);
            UUID siege = definition.siegeId();
            assertTrue(running.towny.call(request("REGION", siege, -1, ADMIN, new Protocol.RegionChoice("eu"))).accepted());
            Protocol.WorkerCommand provision = poll(running.eu).getFirst();
            assertTrue(running.eu.call(request("ACK", siege, -1, PLAYER,
                    new Protocol.WorkerAck(provision.commandId(), 1, true, null))).accepted());
            SiegeEngine engine = new SiegeEngine(new SiegeEngine.Spec(siege, definition.snapshot().snapshotId(), definition.rules()));
            assertTrue(running.eu.call(request("REPORT", siege, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()))).accepted());
            Protocol.SiegeView committed = view(running.towny, siege);
            UUID battleId = UUID.randomUUID();
            Path ledger = directory.resolve("data/ledger/094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8.json");
            Path retained = directory.resolve("retained-ledger.json");
            Files.move(ledger, retained);
            Files.createDirectory(ledger);
            try {
                assertThrows(IOException.class, () -> running.towny.call(request("AUTHORIZE", siege, -1, ADMIN,
                        new Protocol.BattleAuthorization(new SiegeEngine.BattlePlan(battleId, 100, 200), List.of()))));
            } finally {
                Files.delete(ledger);
                Files.move(retained, ledger);
            }
            assertEquals(committed, view(running.towny, siege));
            assertTrue(poll(running.eu).isEmpty(), "A failed save must not publish a queued command");
            Protocol.Request retry = request("AUTHORIZE", siege, -1, ADMIN,
                    new Protocol.BattleAuthorization(new SiegeEngine.BattlePlan(battleId, 300, 400), List.of()));
            Protocol.Response accepted = running.towny.call(retry);
            assertTrue(accepted.accepted(), "The failed attempt must not retain its battle authorization");
            assertEquals(accepted, running.towny.call(retry), "Committed receipts retain exact idempotent replay");
            assertEquals(1, poll(running.eu).size());
        }
    }

    @Test
    void acceptsLargeControlMetadataWithinEightMiBAndRejectsOversizedBodies() throws Exception {
        int limit = 8 * 1024 * 1024;
        Protocol.Request request = request("REGIONS", null, -1, PLAYER,
                Map.of("metadata", "x".repeat(5 * 1024 * 1024)));
        String body = Protocol.JSON.toJson(request);
        try (Running running = start(config())) {
            HttpClient http = HttpClient.newHttpClient();
            URI endpoint = running.base.resolve("v1/control");
            HttpResponse<String> large = http.send(HttpRequest.newBuilder(endpoint)
                    .header("Authorization", "Bearer " + TOWNY_TOKEN)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, large.statusCode());
            assertTrue(Protocol.JSON.fromJson(large.body(), Protocol.Response.class).accepted());

            String atLimit = body + " ".repeat(limit - body.length());
            HttpResponse<String> exact = http.send(HttpRequest.newBuilder(endpoint)
                    .header("Authorization", "Bearer " + TOWNY_TOKEN)
                    .POST(HttpRequest.BodyPublishers.ofString(atLimit)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, exact.statusCode());
            assertTrue(Protocol.JSON.fromJson(exact.body(), Protocol.Response.class).accepted());

            HttpResponse<String> oversized = http.send(HttpRequest.newBuilder(endpoint)
                    .header("Authorization", "Bearer " + TOWNY_TOKEN)
                    .POST(HttpRequest.BodyPublishers.ofString(atLimit + " ")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(413, oversized.statusCode());
            assertEquals("TOO_LARGE", Protocol.JSON.fromJson(oversized.body(), Protocol.Response.class).code());

            HttpResponse<String> worker = http.send(HttpRequest.newBuilder(endpoint)
                    .header("Authorization", "Bearer " + EU_TOKEN)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, worker.statusCode());
            assertEquals("FORBIDDEN", Protocol.JSON.fromJson(worker.body(), Protocol.Response.class).code());
            assertEquals(2, running.server.durableRequests.availablePermits(), "Large parsed reads return their parsing permits");
            assertEquals(6, running.server.durableAdmissions.availablePermits());
            assertEquals(1, running.server.metadataRequests.availablePermits());
            assertEquals(4, running.server.metadataAdmissions.availablePermits());
        }
    }

    @Test
    void listsConfiguredRegionNamesOnlyForTownyWithoutSiegesOrDurableReceipts() throws Exception {
        CoordinatorConfig baseConfig = config();
        String proxyToken = "proxy-region-query-token-for-local-tests-0001";
        Path proxySecret = Files.writeString(directory.resolve("proxy.token"), proxyToken);
        CoordinatorConfig config = new CoordinatorConfig(baseConfig.bindHost(), baseConfig.port(),
                baseConfig.dataDirectory(), baseConfig.maxArtifactBytes(), baseConfig.townyToken(),
                baseConfig.workers(), new CoordinatorConfig.TokenReference(null, proxySecret.toString()), "towny");
        Path ledger = config.dataDirectory().resolve("ledger/094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8.json");
        try (Running running = start(config)) {
            assertFalse(Files.exists(ledger));
            Protocol.Response response = running.towny.call(request("REGIONS", null, -1, PLAYER, null));
            assertTrue(response.accepted(), response.message());
            assertEquals(List.of("eu", "us"), Protocol.read(response, Protocol.Regions.class).regions());
            assertEquals(1, response.data().getAsJsonObject().size(), "Only region names cross the wire");
            assertThrows(UnsupportedOperationException.class,
                    () -> Protocol.read(response, Protocol.Regions.class).regions().add("other"));
            assertEquals("FORBIDDEN", running.eu.call(request("REGIONS", null, -1, ADMIN, null)).code());
            ControlClient proxy = new ControlClient(running.base, proxyToken);
            assertEquals("FORBIDDEN", proxy.call(request("REGIONS", null, -1, ADMIN, null)).code());
            assertFalse(Files.exists(ledger), "Read-only region queries must not write command receipts");
        }
    }

    @Test
    void isolatesRolesRetainsOriginalSnapshotOnRetryAndPersistsQueueAcrossRestart() throws Exception {
        CoordinatorConfig config = config();
        Protocol.Request retry;
        Protocol.Response retryReceipt;
        Protocol.Definition definition;
        Protocol.Assignment original;
        try (Running running = start(config)) {
            definition = declare(running);
            var unauthorized = HttpClient.newHttpClient().send(HttpRequest.newBuilder(running.base.resolve("v1/control"))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(401, unauthorized.statusCode());
            assertFalse(running.eu.call(request("DECLARE", definition.siegeId(), -1, ADMIN, definition)).accepted());
            assertTrue(Protocol.read(running.us.call(request("LIST", null, -1, PLAYER, null)),
                    Protocol.SiegeViews.class).sieges().isEmpty());
            assertFalse(running.towny.call(request("REGION", definition.siegeId(), 1, PLAYER,
                    new Protocol.RegionChoice("eu"))).accepted());
            assertTrue(running.towny.call(request("REGION", definition.siegeId(), 1, ADMIN,
                    new Protocol.RegionChoice("eu"))).accepted());
            Protocol.WorkerCommand provision = poll(running.eu).getFirst();
            original = provision.body(Protocol.Assignment.class);
            assertEquals(List.of(provision), poll(running.eu), "Unacknowledged commands are delivered at least once");
            assertFalse(running.us.call(request("ACK", definition.siegeId(), -1, ADMIN,
                    new Protocol.WorkerAck(provision.commandId(), original.epoch(), true, null))).accepted());
            assertFalse(running.eu.call(request("ACK", definition.siegeId(), -1, ADMIN,
                    new Protocol.WorkerAck(provision.commandId(), original.epoch() + 1, true, null))).accepted());
            assertTrue(running.eu.call(request("ACK", definition.siegeId(), -1, PLAYER,
                    new Protocol.WorkerAck(provision.commandId(), original.epoch(), false, "startup failed"))).accepted());
            Protocol.SiegeView failed = view(running.towny, definition.siegeId());
            assertEquals(Protocol.Lifecycle.PROVISIONING_FAILED, failed.lifecycle());
            Path downloaded = directory.resolve("downloaded.nbt");
            running.eu.download(definition.snapshot().sha256(), downloaded, definition.snapshot().byteLength());
            assertEquals(definition.snapshot().sha256(), ControlClient.sha256(downloaded));
            Protocol.Definition savedDefinition = definition;
            assertThrows(IOException.class, () -> running.us.download(savedDefinition.snapshot().sha256(),
                    directory.resolve("forbidden.nbt"), savedDefinition.snapshot().byteLength()));
            retry = request("RETRY", definition.siegeId(), failed.revision(), ADMIN, null);
            retryReceipt = running.towny.call(retry);
            assertTrue(retryReceipt.accepted());
            Protocol.Assignment retried = poll(running.eu).getFirst().body(Protocol.Assignment.class);
            assertEquals(original, retried);
            assertFalse(running.towny.call(request("REGION", definition.siegeId(), -1, ADMIN,
                    new Protocol.RegionChoice("us"))).accepted());
        }
        try (Running restarted = start(config)) {
            assertEquals(retryReceipt, restarted.towny.call(retry));
            assertEquals(Protocol.Lifecycle.PROVISIONING, view(restarted.towny, definition.siegeId()).lifecycle());
            assertEquals(original, poll(restarted.eu).getFirst().body(Protocol.Assignment.class));
            assertEquals(1, poll(restarted.eu).size());
        }
    }

    @Test
    void validatesAuthorizedResultsAndRetainsOneOutcomeAndSettlementAcrossRestart() throws Exception {
        CoordinatorConfig config = config();
        Protocol.Request terminalRequest;
        Protocol.Response terminalReceipt;
        Protocol.Request settlementRequest;
        Protocol.Response settlementReceipt;
        UUID siegeId;
        try (Running running = start(config)) {
            Protocol.Definition definition = declare(running);
            siegeId = definition.siegeId();
            assertTrue(running.towny.call(request("REGION", siegeId, 1, ADMIN,
                    new Protocol.RegionChoice("eu"))).accepted());
            Protocol.WorkerCommand provision = poll(running.eu).getFirst();
            assertTrue(running.eu.call(request("ACK", siegeId, -1, PLAYER,
                    new Protocol.WorkerAck(provision.commandId(), 1, true, null))).accepted());
            SiegeEngine engine = new SiegeEngine(new SiegeEngine.Spec(siegeId, definition.snapshot().snapshotId(), definition.rules()));
            int commandReceipts = storedLedger().getAsJsonObject("receipts").size();
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()))).accepted());
            engine.tick(10, List.of());
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()))).accepted());
            engine.tick(20, List.of());
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, engine.snapshot()))).accepted());
            var ledger = storedLedger();
            assertEquals(commandReceipts, ledger.getAsJsonObject("receipts").size(), "Progress does not accumulate command receipts");
            assertTrue(ledger.getAsJsonObject("sieges").getAsJsonObject(siegeId.toString()).has("lastReportReceipt"));
            SiegeEngine unauthorized = new SiegeEngine(engine.snapshot().spec());
            unauthorized.authorize(new SiegeEngine.BattlePlan(UUID.randomUUID(), 100, 200), List.of());
            unauthorized.tick(100, List.of());
            unauthorized.tick(200, List.of());
            assertEquals("INVALID", running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, unauthorized.snapshot()))).code());
            SiegeEngine.BattlePlan battle = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
            Protocol.BattleAuthorization authorization = new Protocol.BattleAuthorization(battle, List.of());
            assertTrue(running.towny.call(request("AUTHORIZE", siegeId, view(running.towny, siegeId).revision(),
                    ADMIN, authorization)).accepted());
            engine.authorize(battle, List.of());
            engine.tick(1_000, List.of());
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.ACTIVE, null, engine.snapshot()))).accepted());
            engine = SiegeEngine.restore(engine.snapshot());
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RECOVERY_REQUIRED, "worker restarted", engine.snapshot()))).accepted());
            assertFalse(running.towny.call(request("RECOVER", siegeId, -1, PLAYER, null)).accepted());
            assertTrue(running.towny.call(request("RECOVER", siegeId, -1, ADMIN, null)).accepted());
            Protocol.WorkerCommand recovery = poll(running.eu).stream().filter(command -> command.type().equals("RECOVER"))
                    .findFirst().orElseThrow();
            assertEquals(1, recovery.epoch());
            assertTrue(running.eu.call(request("ACK", siegeId, -1, PLAYER,
                    new Protocol.WorkerAck(recovery.commandId(), 1, true, null))).accepted());
            engine.recover(1_100);
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.ACTIVE, null, engine.snapshot()))).accepted());
            SiegeEngine wrong = new SiegeEngine(new SiegeEngine.Spec(siegeId, UUID.randomUUID(), definition.rules()));
            assertFalse(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, wrong.snapshot()))).accepted());
            engine.tick(2_000, List.of());
            var terminal = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, engine.snapshot());
            assertFalse(running.eu.call(request("REPORT", siegeId, -1, PLAYER,
                    new Protocol.WorkerReport(2, terminal.status(), null, terminal.state()))).accepted());
            terminalRequest = request("REPORT", siegeId, -1, PLAYER, terminal);
            terminalReceipt = running.eu.call(terminalRequest);
            assertTrue(terminalReceipt.accepted(), terminalReceipt.message());
            assertEquals(terminalReceipt, running.eu.call(terminalRequest));
            assertTrue(running.eu.call(request("REPORT", siegeId, -1, PLAYER, terminal)).accepted());
            Protocol.SiegeView ended = view(running.towny, siegeId);
            assertEquals(Protocol.Lifecycle.OUTCOME_RECORDED, ended.lifecycle());
            assertEquals(1, ended.results().size());
            var settled = new Protocol.SettlementReceipt(ended.settlement().outcomeId(), Protocol.SettlementStatus.APPLIED,
                    List.of(new Protocol.EffectReceipt("effect-test", "NOOP", Protocol.EffectStatus.APPLIED, "receipt-test")), null);
            assertFalse(running.eu.call(request("SETTLEMENT", siegeId, -1, ADMIN, settled)).accepted());
            settlementRequest = request("SETTLEMENT", siegeId, -1, PLAYER, settled);
            settlementReceipt = running.towny.call(settlementRequest);
            assertTrue(settlementReceipt.accepted());
            Protocol.Request conflicting = Protocol.request(settlementRequest.commandId(), "SETTLEMENT", siegeId,
                    -1, PLAYER, new Protocol.SettlementReceipt(settled.outcomeId(), Protocol.SettlementStatus.PENDING, List.of(), null));
            assertEquals("CONFLICT", running.towny.call(conflicting).code());
        }
        try (Running restarted = start(config)) {
            assertEquals(terminalReceipt, restarted.eu.call(terminalRequest));
            assertEquals(settlementReceipt, restarted.towny.call(settlementRequest));
            Protocol.SiegeView retained = view(restarted.towny, siegeId);
            assertEquals(1, retained.results().size());
            assertEquals(Protocol.SettlementStatus.APPLIED, retained.settlement().status());
        }
    }

    private Protocol.Definition declare(Running running) throws Exception {
        return declare(running, false);
    }

    private Protocol.Definition declare(Running running, boolean withContext) throws Exception {
        Path artifact = Files.writeString(directory.resolve("snapshot.nbt"), "opaque-compressed-structure-test-payload");
        String hash = ControlClient.sha256(artifact);
        running.towny.upload(artifact, hash);
        UUID siegeId = UUID.randomUUID();
        var snapshot = new Protocol.Snapshot(UUID.randomUUID(), hash, Files.size(artifact),
                new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 16, 64, 16), List.of(), 1);
        var rules = new SiegeEngine.Rules(100, 100, 1, 1, 2, 2, false, 1,
                SiegeEngine.Aggregation.NET, 1);
        var context = withContext ? new TownyContext.Projection(siegeId, 1, 0, List.of(), List.of(), List.of(), List.of(),
                new TownyContext.Settings(false, false, false, false, false, false, false, false, true),
                Map.of("frozenContextProbe", "frozen-towny-graph")) : null;
        var definition = new Protocol.Definition(siegeId, UUID.randomUUID(), UUID.randomUUID(), null,
                "Test town", "Test attackers", "siegewar:normal", snapshot, 8, 30, 8,
                4, 0, 32, rules, 0, 0, false, "siegebridge:outcome-only", Map.of("origin", "test"), context);
        Protocol.Request declaration = request("DECLARE", siegeId, 0, PLAYER, definition);
        Protocol.Response response = running.towny.call(declaration);
        assertTrue(response.accepted(), response.message());
        assertEquals(response, running.towny.call(declaration));
        return definition;
    }

    private List<Protocol.WorkerCommand> poll(ControlClient worker) throws Exception {
        return Protocol.read(worker.call(request("POLL", null, -1, PLAYER, null)), Protocol.WorkerCommands.class).commands();
    }

    private Protocol.SiegeView view(ControlClient client, UUID siegeId) throws Exception {
        Protocol.Response response = client.call(request("GET", siegeId, -1, PLAYER, null));
        assertTrue(response.accepted(), response.message());
        return Protocol.read(response, Protocol.SiegeView.class);
    }

    private static Protocol.Request request(String kind, UUID siegeId, long revision, Protocol.Actor actor, Object body) {
        return Protocol.request(UUID.randomUUID(), kind, siegeId, revision, actor, body);
    }

    private static Protocol.Response httpQuery(HttpClient http, Running running, String token, Protocol.Request query) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(running.base.resolve("v1/control"))
                        .timeout(Duration.ofSeconds(2)).header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(Protocol.JSON.toJson(query))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), query.type());
        return Protocol.JSON.fromJson(response.body(), Protocol.Response.class);
    }

    private com.google.gson.JsonObject storedLedger() throws IOException {
        Path path;
        try (var files = Files.list(directory.resolve("data/ledger"))) {
            path = files.filter(file -> file.getFileName().toString().endsWith(".json")).findFirst().orElseThrow();
        }
        var envelope = Protocol.JSON.fromJson(Files.readString(path), com.google.gson.JsonObject.class);
        byte[] payload = java.util.Base64.getDecoder().decode(envelope.get("payload").getAsString());
        return Protocol.JSON.fromJson(new String(payload, java.nio.charset.StandardCharsets.UTF_8), com.google.gson.JsonObject.class);
    }

    private CoordinatorConfig config() throws IOException {
        Path towny = Files.writeString(directory.resolve("towny.token"), TOWNY_TOKEN);
        Path eu = Files.writeString(directory.resolve("eu.token"), EU_TOKEN);
        Path us = Files.writeString(directory.resolve("us.token"), US_TOKEN);
        return new CoordinatorConfig("127.0.0.1", 0, directory.resolve("data"), 1024 * 1024,
                new CoordinatorConfig.TokenReference(null, towny.toString()),
                List.of(new CoordinatorConfig.Worker("eu-1", "eu", new CoordinatorConfig.TokenReference(null, eu.toString())),
                        new CoordinatorConfig.Worker("us-1", "us", new CoordinatorConfig.TokenReference(null, us.toString()))));
    }

    private Running start(CoordinatorConfig config) throws IOException { return new Running(config); }

    private static final class Running implements AutoCloseable {
        final CoordinatorServer server;
        final URI base;
        final ControlClient towny;
        final ControlClient eu;
        final ControlClient us;
        Running(CoordinatorConfig config) throws IOException {
            server = new CoordinatorServer(config);
            server.start();
            base = URI.create("http://127.0.0.1:" + server.address().getPort() + "/");
            towny = new ControlClient(base, TOWNY_TOKEN);
            eu = new ControlClient(base, EU_TOKEN);
            us = new ControlClient(base, US_TOKEN);
        }
        @Override public void close() throws IOException { server.close(); }
    }
}
