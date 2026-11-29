package com.earthpol.siege.coordinator;

import com.earthpol.siege.chat.ChatProtocol;
import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CustodyServerTest {
    private static final String TOWNY = "towny-custody-tests-token-00000000000000";
    private static final String WORKER = "worker-custody-tests-token-00000000000000";
    private static final String OTHER = "other-worker-custody-tests-token-000000000";
    private static final String PROXY = "proxy-custody-tests-token-00000000000000";
    private static final Protocol.Actor ACTOR = new Protocol.Actor("custody-test", true);
    @TempDir Path directory;

    @Test void transfersOnlyAfterDurableStagingAndRetainsOwnershipAcrossRestartAndReplay() throws Exception {
        CoordinatorConfig config = config(); UUID player = UUID.randomUUID(); UUID transfer = UUID.randomUUID();
        UUID siege; UUID grant;
        Custody.Payload original = payload("original-equipped-items");
        try (Running running = start(config)) {
            var admission = prepare(running, player); siege = admission.siege; grant = admission.grant;
            Custody.Begin begin = new Custody.Begin(transfer, player, siege, Custody.Reason.ENTRY, 0, 1, grant, true, null);
            assertTrue(running.towny.call(request("CUSTODY_BEGIN", begin)).accepted());
            assertTrue(running.towny.call(request("CUSTODY_BEGIN", begin)).accepted());
            assertTrue(route(running, player).allowed());assertEquals("towny",route(running,player).serverName());assertEquals(0,route(running,player).ownershipEpoch());
            assertFalse(advance(running.worker, transfer, player, 0, Custody.Phase.DESTINATION_STAGED, "stage", null).accepted());
            assertTrue(advance(running.towny, transfer, player, 0, Custody.Phase.SOURCE_FROZEN, "source-save", original).accepted());
            assertFalse(advance(running.towny, transfer, player, 0, Custody.Phase.SOURCE_FROZEN, "source-save", payload("changed")).accepted());
            assertTrue(route(running, player).allowed());assertEquals("towny",route(running,player).serverName());assertEquals(0,route(running,player).ownershipEpoch());
        }
        try (Running running = start(config)) {
            Custody.View frozen = get(running.towny, player);
            assertEquals(Custody.Phase.SOURCE_FROZEN, frozen.transfer().phase()); assertEquals(original, frozen.transfer().payload());
            assertEquals(0, frozen.ownershipEpoch());
            assertTrue(advance(running.towny, transfer, player, 0, Custody.Phase.SOURCE_FROZEN, "source-save", original).accepted());
            assertTrue(advance(running.towny, transfer, player, 0, Custody.Phase.ESCROWED, "source-drained", null).accepted());
            Custody.Route route = route(running, player); assertTrue(route.allowed()); assertEquals("siege-eu", route.serverName());
            assertEquals(1, route.ownershipEpoch());
            assertEquals(0, get(running.worker, player).ownershipEpoch(), "Routing never grants inventory ownership");
            assertTrue(advance(running.worker, transfer, player, 0, Custody.Phase.DESTINATION_STAGED, "stage-save", null).accepted());
            assertFalse(advance(running.towny, transfer, player, 0, Custody.Phase.OWNERSHIP_COMMITTED, "stage-save", null).accepted());
            assertFalse(advance(running.worker, transfer, player, 0, Custody.Phase.OWNERSHIP_COMMITTED, "wrong-stage", null).accepted());
            assertTrue(advance(running.worker, transfer, player, 0, Custody.Phase.OWNERSHIP_COMMITTED, "stage-save", null).accepted());
            assertEquals(1, get(running.worker, player).ownershipEpoch());
            assertEquals("FORBIDDEN", chat(running.worker, player).code(), "Ownership alone does not authorize active chat");
            assertEquals(Custody.Kind.WORKER, get(running.worker, player).owner().kind());
            assertTrue(advance(running.worker, transfer, player, 0, Custody.Phase.OWNERSHIP_COMMITTED, "stage-save", null).accepted());
            assertFalse(advance(running.worker, transfer, player, 0, Custody.Phase.ACTIVATED, "active-save", null).accepted());
            assertTrue(advance(running.worker, transfer, player, 1, Custody.Phase.ACTIVATED, "active-save", null).accepted());
            assertTrue(advance(running.worker, transfer, player, 1, Custody.Phase.COMPLETE, "finished", null).accepted());
            assertTrue(chat(running.worker, player).accepted());
            assertEquals("FORBIDDEN", chat(running.other, player).code());
            assertEquals(1, Protocol.read(running.towny.chatCall(request(ChatProtocol.TOWNY_EXCHANGE,
                    new ChatProtocol.TownyExchange(List.of(), List.of()))), ChatProtocol.TownyInbox.class).events().size());
            assertEquals(1, Protocol.read(running.worker.call(request("CUSTODY_POLL", null)), Custody.Views.class).players().size());
        }
        try (Running running = start(config)) {
            assertEquals(Custody.Phase.COMPLETE, get(running.worker, player).transfer().phase());
            assertTrue(chat(running.worker, player).accepted(), "Persisted completed custody rebuilds chat access");
            assertEquals("siege-eu", route(running, player).serverName());
            UUID returning = UUID.randomUUID();
            Custody.Begin begin = new Custody.Begin(returning, player, siege, Custody.Reason.RETURN, 1, 1, null, false, null);
            assertTrue(running.worker.call(request("CUSTODY_BEGIN", begin)).accepted());
            assertEquals("FORBIDDEN", chat(running.worker, player).code(), "Departure immediately revokes chat ownership");
            assertTrue(Protocol.read(running.towny.chatCall(request(ChatProtocol.TOWNY_EXCHANGE,
                    new ChatProtocol.TownyExchange(List.of(), List.of()))), ChatProtocol.TownyInbox.class).events().isEmpty());
            assertFalse(advance(running.worker, transfer, player, 1, Custody.Phase.COMPLETE, "finished", null).accepted(), "Old receipt cannot overwrite a newer transfer");
            finish(running.worker, running.towny, returning, player, 1, payload("loot-and-surviving-gear"));
            assertEquals(Custody.Backend.towny(), get(running.towny, player).owner());
            assertEquals(2, get(running.towny, player).ownershipEpoch()); assertEquals("towny", route(running, player).serverName());
        }
    }

    @Test void pendingSourceReconnectRequiresHealthyOwnerAndNeverRoutesDestinationEarly()throws Exception {
        try(Running running=start(config())) {
            UUID player=UUID.randomUUID();var admission=prepare(running,player);UUID transfer=UUID.randomUUID();
            assertTrue(running.towny.call(request("CUSTODY_BEGIN",new Custody.Begin(transfer,player,admission.siege,Custody.Reason.ENTRY,0,1,admission.grant,true,null))).accepted());
            var source=route(running,player);assertTrue(source.allowed());assertEquals("towny",source.serverName());assertEquals(0,source.ownershipEpoch());
            var unavailable=new Custody.Capability("paper-items-v1","1.21.8",4440,List.of("paper-core"),false,System.currentTimeMillis()+90_000);
            assertTrue(running.towny.call(request("CUSTODY_CAPABILITY",unavailable)).accepted());assertFalse(route(running,player).allowed());
            var available=new Custody.Capability("paper-items-v1","1.21.8",4440,List.of("paper-core"),true,System.currentTimeMillis()+90_000);
            assertTrue(running.towny.call(request("CUSTODY_CAPABILITY",available)).accepted());
            assertTrue(advance(running.towny,transfer,player,0,Custody.Phase.SOURCE_FROZEN,"source",payload("gear")).accepted());
            assertEquals("towny",route(running,player).serverName());assertEquals(0,route(running,player).ownershipEpoch());
            assertTrue(running.towny.call(request("CUSTODY_RECONCILE",new Custody.Evidence(player,transfer,"Held"))).accepted());
            assertFalse(route(running,player).allowed());
        }
    }

    @Test void requiresAcceptedPoliciesAndAssignmentAndKeepsProxyStrictlyReadOnly() throws Exception {
        try (Running running = start(config())) {
            UUID player = UUID.randomUUID(); var admission = prepare(running, player);
            Custody.Begin valid = new Custody.Begin(UUID.randomUUID(), player, admission.siege, Custody.Reason.ENTRY,
                    0, 1, admission.grant, true, null);
            assertFalse(running.worker.call(request("CUSTODY_BEGIN", valid)).accepted());
            assertFalse(running.proxy.call(request("CUSTODY_BEGIN", valid)).accepted());
            assertFalse(running.proxy.call(request("CUSTODY_GET", new Custody.Player(player))).accepted());
            assertFalse(running.proxy.call(Protocol.request(UUID.randomUUID(), "LIST", null, -1, ACTOR, null)).accepted());
            assertFalse(running.other.call(request("CUSTODY_GET", new Custody.Player(player))).accepted());
            assertFalse(running.towny.call(request("CUSTODY_BEGIN", new Custody.Begin(UUID.randomUUID(), player,
                    admission.siege, Custody.Reason.ENTRY, 0, 1, admission.grant, false, null))).accepted());
            assertFalse(running.towny.call(request("CUSTODY_BEGIN", new Custody.Begin(UUID.randomUUID(), player,
                    admission.siege, Custody.Reason.ENTRY, 0, 2, admission.grant, true, null))).accepted());
            assertFalse(running.towny.call(request("CUSTODY_BEGIN", new Custody.Begin(UUID.randomUUID(), player,
                    admission.siege, Custody.Reason.ENTRY, 0, 1, UUID.randomUUID(), true, null))).accepted());
            assertTrue(running.towny.call(request("CUSTODY_BEGIN", valid)).accepted());
            assertFalse(running.other.call(request("CUSTODY_GET", new Custody.Player(player))).accepted());
            var routes = Protocol.read(running.proxy.call(request("CUSTODY_POLL", null)), Custody.Routes.class);
            assertEquals(1, routes.routes().size());
            String json = Protocol.JSON.toJson(routes); assertFalse(json.contains("itemsBase64")); assertFalse(json.contains("payload"));
            assertTrue(running.towny.call(request("CUSTODY_RECONCILE", new Custody.Evidence(player, valid.transferId(), "Unclean source save"))).accepted());
            assertFalse(route(running, player).allowed());
            assertFalse(advance(running.towny, valid.transferId(), player, 0, Custody.Phase.SOURCE_FROZEN, "guess", payload("guess")).accepted());
        }
    }

    @Test void deathReturnHasOneImmutableIdentityAndCannotReplayOriginalGear() throws Exception {
        try (Running running = start(config())) {
            UUID player = UUID.randomUUID(); var admission = prepare(running, player); UUID entry = UUID.randomUUID();
            assertTrue(running.towny.call(request("CUSTODY_BEGIN", new Custody.Begin(entry, player, admission.siege,
                    Custody.Reason.ENTRY, 0, 1, admission.grant, true, null))).accepted());
            finish(running.towny, running.worker, entry, player, 0, payload("gear-before-death"));
            UUID death = UUID.randomUUID(); UUID returning = UUID.randomUUID();
            assertTrue(running.worker.call(request("CUSTODY_BEGIN", new Custody.Begin(returning, player, admission.siege,
                    Custody.Reason.DEATH, 1, 1, null, false, death))).accepted());
            finish(running.worker, running.towny, returning, player, 1, payload("post-death-retained-items-only"));
            assertEquals(payload("post-death-retained-items-only"), get(running.towny, player).transfer().payload());
            UUID reentry = UUID.randomUUID();
            assertTrue(running.towny.call(request("CUSTODY_BEGIN", new Custody.Begin(reentry, player, admission.siege,
                    Custody.Reason.ENTRY, 2, 1, admission.grant, true, null))).accepted());
            finish(running.towny, running.worker, reentry, player, 2, payload("new-supplies"));
            assertFalse(running.worker.call(request("CUSTODY_BEGIN", new Custody.Begin(UUID.randomUUID(), player,
                    admission.siege, Custody.Reason.DEATH, 3, 1, null, false, death))).accepted());
        }
    }

    @Test void refusesIncompatibleOrQuarantinedBackendsBeforeTakingCustody() throws Exception {
        try (Running running = start(config())) {
            UUID player = UUID.randomUUID(); var admission = prepare(running, player);
            Custody.Begin begin = new Custody.Begin(UUID.randomUUID(), player, admission.siege, Custody.Reason.ENTRY,
                    0, 1, admission.grant, true, null);
            var incompatible = new Custody.Capability("paper-items-v1", "1.21.9", 4500, List.of("paper-core"), true,
                    System.currentTimeMillis() + 90_000);
            assertTrue(running.worker.call(request("CUSTODY_CAPABILITY", incompatible)).accepted());
            assertEquals("INCOMPATIBLE", running.towny.call(request("CUSTODY_BEGIN", begin)).code());
            assertNull(get(running.towny, player).transfer());
            var quarantined = new Custody.Capability("paper-items-v1", "1.21.8", 4440, List.of("paper-core"), false,
                    System.currentTimeMillis() + 90_000);
            assertTrue(running.worker.call(request("CUSTODY_CAPABILITY", quarantined)).accepted());
            assertEquals("UNAVAILABLE", running.towny.call(request("CUSTODY_BEGIN", begin)).code());
            assertFalse(running.proxy.call(request("CUSTODY_CAPABILITY", quarantined)).accepted());
            assertTrue(running.towny.call(request("CUSTODY_CAPABILITY", quarantined)).accepted());
            assertFalse(route(running, UUID.randomUUID()).allowed(), "A quarantined main backend cannot receive fresh joins");
        }
    }

    @Test void refusesToInventMainOwnershipWhenAnInitializedCustodyLedgerDisappears() throws Exception {
        CoordinatorConfig config = config();
        try (Running running = start(config)) { assertTrue(route(running, UUID.randomUUID()).allowed()); }
        Path custodyFile;
        try (var files = Files.list(directory.resolve("data/custody"))) {
            custodyFile = files.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
        }
        Files.delete(custodyFile);
        assertThrows(java.io.IOException.class, () -> start(config));
    }

    @Test void storesInventoryImagesSeparatelyAndRefusesAdvancementWhenAnImageDisappears() throws Exception {
        try (Running running = start(config())) {
            UUID player = UUID.randomUUID(); var admission = prepare(running, player); UUID transfer = UUID.randomUUID();
            assertTrue(running.towny.call(request("CUSTODY_BEGIN", new Custody.Begin(transfer, player, admission.siege,
                    Custody.Reason.ENTRY, 0, 1, admission.grant, true, null))).accepted());
            assertTrue(advance(running.towny, transfer, player, 0, Custody.Phase.SOURCE_FROZEN, "source-save", payload("nested-items")).accepted());
            Path ledgerFile;
            try (var files = Files.list(directory.resolve("data/custody"))) {
                ledgerFile = files.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
            }
            var envelope = Protocol.JSON.fromJson(Files.readString(ledgerFile), com.google.gson.JsonObject.class);
            String ledgerJson = new String(Base64.getDecoder().decode(envelope.get("payload").getAsString()),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(ledgerJson.contains("itemsBase64")); assertTrue(ledgerJson.contains("payloadFingerprint"));
            Files.delete(directory.resolve("data/custody-payloads/" + transfer + ".json"));
            assertThrows(java.io.IOException.class, () -> get(running.towny, player));
            assertThrows(java.io.IOException.class, () -> advance(running.towny, transfer, player, 0,
                    Custody.Phase.ESCROWED, "source-drained", null));
            var compact = Protocol.read(running.towny.call(request("CUSTODY_POLL", null)), Custody.Views.class).players().getFirst();
            assertEquals(0, compact.ownershipEpoch()); assertNull(compact.transfer().payload());
            assertFalse(route(running, player).allowed());
        }
    }

    private static void finish(ControlClient source, ControlClient destination, UUID transfer, UUID player,
                               long epoch, Custody.Payload payload) throws Exception {
        assertTrue(advance(source, transfer, player, epoch, Custody.Phase.SOURCE_FROZEN, "saved-source", payload).accepted());
        assertTrue(advance(source, transfer, player, epoch, Custody.Phase.ESCROWED, "drained-source", null).accepted());
        assertTrue(advance(destination, transfer, player, epoch, Custody.Phase.DESTINATION_STAGED, "staged-destination", null).accepted());
        assertTrue(advance(destination, transfer, player, epoch, Custody.Phase.OWNERSHIP_COMMITTED, "staged-destination", null).accepted());
        assertTrue(advance(destination, transfer, player, epoch + 1, Custody.Phase.ACTIVATED, "activated-destination", null).accepted());
        assertTrue(advance(destination, transfer, player, epoch + 1, Custody.Phase.COMPLETE, "complete", null).accepted());
    }
    private static Protocol.Response advance(ControlClient client, UUID transfer, UUID player, long epoch,
                                              Custody.Phase phase, String receipt, Custody.Payload payload) throws Exception {
        return client.call(request("CUSTODY_ADVANCE", new Custody.Advance(transfer, player, epoch, phase, receipt, payload)));
    }
    private static Custody.View get(ControlClient client, UUID player) throws Exception {
        return Protocol.read(client.call(request("CUSTODY_GET", new Custody.Player(player))), Custody.View.class);
    }
    private static Custody.Route route(Running running, UUID player) throws Exception {
        return Protocol.read(running.proxy.call(request("CUSTODY_ROUTE", new Custody.Player(player))), Custody.Route.class);
    }
    private static Custody.Payload payload(String value) {
        return new Custody.Payload("paper-items-v1", "1.21.8", 4440,
                Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of("xp", "12"));
    }
    private static Protocol.Request request(String type, Object payload) {
        return Protocol.request(UUID.randomUUID(), type, null, -1, ACTOR, payload);
    }
    private static Protocol.Response chat(ControlClient client, UUID player) throws Exception {
        var body = new com.google.gson.JsonObject(); body.addProperty("text", "controlled-chat-test");
        return client.chatCall(request(ChatProtocol.WORKER_EXCHANGE, new ChatProtocol.WorkerExchange(
                List.of(new ChatProtocol.Event(UUID.randomUUID(), player, ChatProtocol.TEXT, body)), List.of())));
    }
    private Admission prepare(Running running, UUID player) throws Exception {
        Path artifact = directory.resolve("template.nbt"); Files.writeString(artifact, "bounded-test-structure");
        String hash = ControlClient.sha256(artifact); running.towny.upload(artifact, hash);
        UUID siege = UUID.randomUUID();
        var rules = new SiegeEngine.Rules(1000, 1000, 1, 1, 1, 1, false, 1, SiegeEngine.Aggregation.NET, 1);
        var snapshot = new Protocol.Snapshot(UUID.randomUUID(), hash, Files.size(artifact),
                new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 100, 100, 100), List.of(), 1);
        var definition = new Protocol.Definition(siege, UUID.randomUUID(), UUID.randomUUID(), null, "Town", "Attackers",
                "test:conquest", snapshot, 20, 20, 20, 5, -4, 90, rules, 0, 0, true, "test:politics", Map.of());
        assertTrue(running.towny.call(Protocol.request(UUID.randomUUID(), "DECLARE", siege, -1, ACTOR, definition)).accepted());
        assertTrue(running.towny.call(Protocol.request(UUID.randomUUID(), "REGION", siege, -1, ACTOR, new Protocol.RegionChoice("eu"))).accepted());
        var commands = Protocol.read(running.worker.call(Protocol.request(UUID.randomUUID(), "POLL", null, -1, ACTOR, null)), Protocol.WorkerCommands.class);
        var provision = commands.commands().stream().filter(command -> command.siegeId().equals(siege)).findFirst().orElseThrow();
        assertTrue(running.worker.call(Protocol.request(UUID.randomUUID(), "ACK", siege, -1, ACTOR,
                new Protocol.WorkerAck(provision.commandId(), 1, true, null))).accepted());
        UUID grant = UUID.randomUUID(); long now = System.currentTimeMillis();
        assertTrue(running.towny.call(Protocol.request(UUID.randomUUID(), "GRANT", siege, -1, ACTOR,
                new Protocol.GrantUpdate(new SiegeEngine.Grant(grant, player, SiegeEngine.Side.ATTACKERS,
                        Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE), null, now - 1000, now + 300_000)))).accepted());
        return new Admission(siege, grant);
    }
    private CoordinatorConfig config() throws Exception {
        return new CoordinatorConfig("127.0.0.1", 0, directory.resolve("data"), 1_000_000, token("towny", TOWNY),
                List.of(new CoordinatorConfig.Worker("eu-1", "eu", token("worker", WORKER), "siege-eu"),
                        new CoordinatorConfig.Worker("us-1", "us", token("other", OTHER), "siege-us")), token("proxy", PROXY), "towny");
    }
    private CoordinatorConfig.TokenReference token(String name, String value) throws Exception {
        Path path = directory.resolve(name + ".token"); Files.writeString(path, value);
        return new CoordinatorConfig.TokenReference(null, path.toString());
    }
    private Running start(CoordinatorConfig config) throws Exception {
        CoordinatorServer server = new CoordinatorServer(config); server.start();
        URI base = URI.create("http://127.0.0.1:" + server.address().getPort() + "/");
        Running running = new Running(server, new ControlClient(base, TOWNY), new ControlClient(base, WORKER),
                new ControlClient(base, OTHER), new ControlClient(base, PROXY));
        var capability = new Custody.Capability("paper-items-v1", "1.21.8", 4440, List.of("paper-core"), true,
                System.currentTimeMillis() + 90_000);
        assertTrue(running.towny.call(request("CUSTODY_CAPABILITY", capability)).accepted());
        assertTrue(running.worker.call(request("CUSTODY_CAPABILITY", capability)).accepted());
        return running;
    }
    private record Admission(UUID siege, UUID grant) { }
    private record Running(CoordinatorServer server, ControlClient towny, ControlClient worker,
                           ControlClient other, ControlClient proxy) implements AutoCloseable {
        @Override public void close() throws Exception { server.close(); }
    }
}
