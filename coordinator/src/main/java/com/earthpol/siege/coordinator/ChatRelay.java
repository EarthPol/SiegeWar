package com.earthpol.siege.coordinator;

import com.earthpol.siege.chat.ChatProtocol;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.google.gson.JsonParseException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** Bounded in-memory mailboxes; no chat operation acquires or persists the gameplay ledger. */
final class ChatRelay {
    static final long MESSAGE_TTL_MILLIS = 10_000, RECEIPT_TTL_MILLIS = 30_000;
    static final int MAX_PENDING = 1024, MAX_MAILBOX_BYTES = 4 * 1024 * 1024, MAX_RECEIPTS = 8192;
    private final Set<String> workers;
    record Owner(Custody.Backend backend, long ownershipEpoch) { }
    private final Function<UUID, Owner> ownership;
    private final LongSupplier clock;
    private final LinkedHashMap<UUID, Pending> towny = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<UUID, Pending>> downstream = new HashMap<>();
    private final LinkedHashMap<String, Receipt> receipts = new LinkedHashMap<>();

    ChatRelay(CoordinatorConfig config, Function<UUID, Owner> ownership) {
        this(config.workers().stream().map(CoordinatorConfig.Worker::id).collect(java.util.stream.Collectors.toSet()),
                ownership, System::currentTimeMillis);
    }

    ChatRelay(Set<String> workers, Function<UUID, Owner> ownership, LongSupplier clock) {
        this.workers = Set.copyOf(workers); this.ownership = ownership; this.clock = clock;
        workers.forEach(worker -> downstream.put(worker, new LinkedHashMap<>()));
    }

    synchronized Protocol.Response handle(ControlAuth.Principal principal, Protocol.Request request) {
        long now = clock.getAsLong();
        purge(now);
        try {
            if (request.type().equals(ChatProtocol.WORKER_EXCHANGE)) {
                require(principal.role() == ControlAuth.Role.WORKER && workers.contains(principal.workerId()),
                        "FORBIDDEN", "Only an authenticated worker may exchange its chat");
                var exchange = Protocol.body(request, ChatProtocol.WorkerExchange.class);
                var admissions = prepare(exchange.upstream().stream()
                        .map(event -> new ChatProtocol.RoutedEvent(principal.workerId(), event)).toList(), true, now);
                checkCapacity(towny, admissions);
                acknowledge(downstream.get(principal.workerId()), exchange.acknowledgments());
                commit(towny, admissions, now);
                return Protocol.Response.ok(0, new ChatProtocol.WorkerInbox(downstream.get(principal.workerId()).values()
                        .stream().limit(ChatProtocol.MAX_BATCH).map(item -> item.routed.event()).toList()));
            }
            if (request.type().equals(ChatProtocol.TOWNY_EXCHANGE)) {
                require(principal.role() == ControlAuth.Role.TOWNY, "FORBIDDEN", "Only Towny may authorize chat deliveries");
                var exchange = Protocol.body(request, ChatProtocol.TownyExchange.class);
                var admissions = prepare(exchange.downstream(), false, now);
                Map<String, List<Pending>> grouped = new HashMap<>();
                admissions.forEach(item -> grouped.computeIfAbsent(item.routed.workerId(), ignored -> new ArrayList<>()).add(item));
                grouped.forEach((worker, items) -> checkCapacity(downstream.get(worker), items));
                acknowledge(towny, exchange.acknowledgments());
                grouped.forEach((worker, items) -> commit(downstream.get(worker), items, now));
                return Protocol.Response.ok(0, new ChatProtocol.TownyInbox(towny.values().stream()
                        .limit(ChatProtocol.MAX_BATCH).map(item -> item.routed).toList()));
            }
            return Protocol.Response.error("INVALID", "Unsupported chat exchange", 0);
        } catch (Rejected exception) {
            return Protocol.Response.error(exception.code, exception.getMessage(), 0);
        } catch (JsonParseException | IllegalArgumentException | NullPointerException exception) {
            return Protocol.Response.error("INVALID", "Malformed chat exchange", 0);
        }
    }

    private List<Pending> prepare(List<ChatProtocol.RoutedEvent> events, boolean upstream, long now) {
        List<Pending> result = new ArrayList<>();
        Map<String, String> batch = new HashMap<>();
        for (var routed : events) {
            var event = routed.event();
            require(workers.contains(routed.workerId()), "FORBIDDEN", "Unknown chat worker");
            require(upstream ? Set.of(ChatProtocol.PRESENCE, ChatProtocol.TEXT, ChatProtocol.COMMAND).contains(event.kind())
                    : Set.of(ChatProtocol.DELIVERY, ChatProtocol.STATE).contains(event.kind()),
                    "INVALID", "Chat event kind is not allowed in this direction");
            Owner owner = owner(routed);
            require(owner != null, "FORBIDDEN", "Player is not active in this worker's committed custody");
            int bytes = Protocol.JSON.toJson(routed).getBytes(StandardCharsets.UTF_8).length;
            require(bytes <= (upstream ? 8 * 1024 : 64 * 1024), "TOO_LARGE", "Chat event exceeds its size limit");
            String key = (upstream ? "up:" : "down:") + event.id();
            String fingerprint = Protocol.fingerprint(routed);
            Receipt prior = receipts.get(key);
            String inBatch = batch.putIfAbsent(key, fingerprint);
            require((prior == null || prior.fingerprint.equals(fingerprint))
                            && (inBatch == null || inBatch.equals(fingerprint)),
                    "CONFLICT", "Chat event identity was already used with different content");
            if (prior == null && inBatch == null)
                result.add(new Pending(routed, owner, bytes, now + MESSAGE_TTL_MILLIS, key, fingerprint));
        }
        require(receipts.size() + result.size() <= MAX_RECEIPTS, "BUSY", "Chat receipt capacity is temporarily full");
        return result;
    }

    private static void checkCapacity(Map<UUID, Pending> mailbox, List<Pending> admissions) {
        long bytes = mailbox.values().stream().mapToLong(item -> item.bytes).sum()
                + admissions.stream().mapToLong(item -> item.bytes).sum();
        require(mailbox.size() + admissions.size() <= MAX_PENDING && bytes <= MAX_MAILBOX_BYTES,
                "BUSY", "Chat mailbox is temporarily full");
    }

    private static void acknowledge(Map<UUID, Pending> mailbox, List<UUID> ids) { ids.forEach(mailbox::remove); }

    private void commit(Map<UUID, Pending> mailbox, List<Pending> admissions, long now) {
        admissions.forEach(item -> {
            mailbox.put(item.routed.event().id(), item);
            receipts.put(item.receiptKey, new Receipt(item.fingerprint, now + RECEIPT_TTL_MILLIS));
        });
    }

    private Owner owner(ChatProtocol.RoutedEvent event) {
        Owner owner = ownership.apply(event.event().playerId());
        Custody.Backend backend = owner == null ? null : owner.backend();
        return backend != null && backend.kind() == Custody.Kind.WORKER
                && event.workerId().equals(backend.workerId()) ? owner : null;
    }

    private void purge(long now) {
        receipts.values().removeIf(receipt -> receipt.expiresAt <= now);
        purge(towny, now); downstream.values().forEach(mailbox -> purge(mailbox, now));
    }

    private void purge(Map<UUID, Pending> mailbox, long now) {
        mailbox.values().removeIf(item -> item.expiresAt <= now || !item.owner.equals(owner(item.routed)));
    }

    private static void require(boolean allowed, String code, String message) {
        if (!allowed) throw new Rejected(code, message);
    }
    private record Pending(ChatProtocol.RoutedEvent routed, Owner owner, int bytes, long expiresAt,
                           String receiptKey, String fingerprint) { }
    private record Receipt(String fingerprint, long expiresAt) { }
    private static final class Rejected extends RuntimeException {
        final String code;
        Rejected(String code, String message) { super(message); this.code = code; }
    }
}
