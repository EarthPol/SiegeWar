package com.earthpol.siege.coordinator;

import com.earthpol.siege.chat.ChatProtocol;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ChatRelayTest {
    private static final ControlAuth.Principal TOWNY = new ControlAuth.Principal(ControlAuth.Role.TOWNY, null, null);
    private static final ControlAuth.Principal EU = new ControlAuth.Principal(ControlAuth.Role.WORKER, "eu-1", "eu");
    private static final ControlAuth.Principal US = new ControlAuth.Principal(ControlAuth.Role.WORKER, "us-1", "us");
    private static final ControlAuth.Principal PROXY = new ControlAuth.Principal(ControlAuth.Role.PROXY, null, null);
    private final UUID player = UUID.randomUUID(), siege = UUID.randomUUID();
    private final Map<UUID, ChatRelay.Owner> owners = new HashMap<>(Map.of(player, new ChatRelay.Owner(backend(1), 1)));
    private final AtomicLong now = new AtomicLong(1000);
    private final ChatRelay relay = new ChatRelay(Set.of("eu-1", "us-1"), owners::get, now::get);

    @Test void exchangesBothDirectionsWithAcknowledgmentsAndReplayDeduplication() {
        var text = event(ChatProtocol.TEXT, player, "hello");
        assertTrue(worker(EU, List.of(text), List.of()).accepted());
        assertTrue(worker(EU, List.of(text), List.of()).accepted());
        assertEquals(List.of(new ChatProtocol.RoutedEvent("eu-1", text)), townyEvents());
        assertEquals(townyEvents(), townyEvents());
        var delivery = event(ChatProtocol.DELIVERY, player, "rendered hello");
        assertTrue(towny(List.of(route(delivery)), List.of(text.id())).accepted());
        assertTrue(townyEvents().isEmpty());
        assertEquals(List.of(delivery), workerEvents(EU));
        assertTrue(worker(EU, List.of(text), List.of(delivery.id())).accepted());
        assertTrue(townyEvents().isEmpty(), "A lost response cannot duplicate accepted input");
        assertTrue(workerEvents(EU).isEmpty());
        assertTrue(towny(List.of(route(delivery)), List.of()).accepted());
        assertTrue(workerEvents(EU).isEmpty(), "Replay cannot reinsert acknowledged delivery");
    }

    @Test void rejectsWrongRolesOwnersDirectionsConflictingIdsAndOversizedBodies() {
        var text = event(ChatProtocol.TEXT, player, "original");
        assertEquals("FORBIDDEN", worker(PROXY, List.of(), List.of()).code());
        assertEquals("FORBIDDEN", worker(TOWNY, List.of(), List.of()).code());
        assertEquals("FORBIDDEN", relay.handle(EU, request(ChatProtocol.TOWNY_EXCHANGE,
                new ChatProtocol.TownyExchange(List.of(), List.of()))).code());
        assertEquals("FORBIDDEN", worker(US, List.of(text), List.of()).code());
        assertEquals("INVALID", worker(EU, List.of(event(ChatProtocol.DELIVERY, player, "x")), List.of()).code());
        assertEquals("INVALID", towny(List.of(route(text)), List.of()).code());
        assertTrue(worker(EU, List.of(text), List.of()).accepted());
        var changed = new ChatProtocol.Event(text.id(), player, ChatProtocol.TEXT, body("different"));
        assertEquals("CONFLICT", worker(EU, List.of(changed), List.of()).code());
        assertEquals("TOO_LARGE", worker(EU, List.of(event(ChatProtocol.TEXT, player, "x".repeat(8192))), List.of()).code());
        assertEquals(List.of(route(text)), townyEvents());
    }

    @Test void invalidBatchesNeitherPartiallyAdmitNorAcknowledgeMessages() {
        var pending = event(ChatProtocol.DELIVERY, player, "pending");
        assertTrue(towny(List.of(route(pending)), List.of()).accepted());
        var valid = event(ChatProtocol.TEXT, player, "valid");
        var invalid = event(ChatProtocol.TEXT, UUID.randomUUID(), "unknown player");
        assertEquals("FORBIDDEN", worker(EU, List.of(valid, invalid), List.of(pending.id())).code());
        assertTrue(townyEvents().isEmpty());
        assertEquals(List.of(pending), workerEvents(EU));
        var conflict = new ChatProtocol.Event(valid.id(), player, ChatProtocol.TEXT, body("changed"));
        assertEquals("CONFLICT", worker(EU, List.of(valid, conflict), List.of()).code());
        assertTrue(townyEvents().isEmpty());
    }

    @Test void expiresMessagesAndRechecksCustodyIncludingAssignmentEpoch() {
        var input = event(ChatProtocol.TEXT, player, "before reassignment");
        var delivery = event(ChatProtocol.DELIVERY, player, "before reassignment");
        assertTrue(worker(EU, List.of(input), List.of()).accepted());
        assertTrue(towny(List.of(route(delivery)), List.of()).accepted());
        owners.put(player, new ChatRelay.Owner(backend(1), 3));
        assertTrue(townyEvents().isEmpty());
        assertTrue(workerEvents(EU).isEmpty());
        assertTrue(worker(EU, List.of(event(ChatProtocol.TEXT, player, "old assignment")), List.of()).accepted());
        owners.put(player, new ChatRelay.Owner(backend(2), 3));
        assertTrue(townyEvents().isEmpty());
        var fresh = event(ChatProtocol.TEXT, player, "expires");
        assertTrue(worker(EU, List.of(fresh), List.of()).accepted());
        now.addAndGet(ChatRelay.MESSAGE_TTL_MILLIS);
        assertTrue(townyEvents().isEmpty());
        assertTrue(worker(EU, List.of(fresh), List.of()).accepted());
        assertTrue(townyEvents().isEmpty(), "Expired messages retain bounded replay receipts");
        owners.remove(player);
        assertEquals("FORBIDDEN", worker(EU, List.of(event(ChatProtocol.PRESENCE, player, "x")), List.of()).code());
    }

    @Test void boundedMailboxBackpressurePreservesTheWholeRejectedBatch() {
        for (int batch = 0; batch < ChatRelay.MAX_PENDING / ChatProtocol.MAX_BATCH; batch++) {
            List<ChatProtocol.Event> events = new ArrayList<>();
            for (int item = 0; item < ChatProtocol.MAX_BATCH; item++) events.add(event(ChatProtocol.TEXT, player, "bounded"));
            assertTrue(worker(EU, events, List.of()).accepted());
        }
        var overflow = event(ChatProtocol.TEXT, player, "overflow");
        assertEquals("BUSY", worker(EU, List.of(overflow), List.of()).code());
        var pending = townyEvents();
        assertEquals(ChatProtocol.MAX_BATCH, pending.size());
        assertTrue(towny(List.of(), pending.stream().map(item -> item.event().id()).toList()).accepted());
        assertTrue(worker(EU, List.of(overflow), List.of()).accepted(), "Rejected input retries when capacity returns");
    }

    private Custody.Backend backend(long epoch) { return new Custody.Backend(Custody.Kind.WORKER, "eu-1", siege, epoch); }
    private static JsonObject body(String text) { var body = new JsonObject(); body.addProperty("text", text); return body; }
    private static ChatProtocol.Event event(String kind, UUID player, String text) {
        return new ChatProtocol.Event(UUID.randomUUID(), player, kind, body(text));
    }
    private static ChatProtocol.RoutedEvent route(ChatProtocol.Event event) { return new ChatProtocol.RoutedEvent("eu-1", event); }
    private Protocol.Response worker(ControlAuth.Principal principal, List<ChatProtocol.Event> events, List<UUID> acknowledgments) {
        return relay.handle(principal, request(ChatProtocol.WORKER_EXCHANGE, new ChatProtocol.WorkerExchange(events, acknowledgments)));
    }
    private Protocol.Response towny(List<ChatProtocol.RoutedEvent> events, List<UUID> acknowledgments) {
        return relay.handle(TOWNY, request(ChatProtocol.TOWNY_EXCHANGE, new ChatProtocol.TownyExchange(events, acknowledgments)));
    }
    private List<ChatProtocol.RoutedEvent> townyEvents() {
        return Protocol.read(towny(List.of(), List.of()), ChatProtocol.TownyInbox.class).events();
    }
    private List<ChatProtocol.Event> workerEvents(ControlAuth.Principal principal) {
        return Protocol.read(worker(principal, List.of(), List.of()), ChatProtocol.WorkerInbox.class).events();
    }
    private static Protocol.Request request(String type, Object body) {
        return Protocol.request(UUID.randomUUID(), type, null, -1, Protocol.Actor.system("chat-test"), body);
    }
}
