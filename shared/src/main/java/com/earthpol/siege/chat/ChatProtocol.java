package com.earthpol.siege.chat;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Ephemeral chat transport. Towny alone authorizes channels and renders deliveries. */
public final class ChatProtocol {
    public static final String WORKER_EXCHANGE = "CHAT_WORKER_EXCHANGE";
    public static final String TOWNY_EXCHANGE = "CHAT_TOWNY_EXCHANGE";
    public static final String PRESENCE = "PRESENCE", TEXT = "TEXT", COMMAND = "COMMAND";
    public static final String DELIVERY = "DELIVERY", STATE = "STATE";
    public static final int MAX_BATCH = 64;
    private ChatProtocol() { }

    /** Every recipient delivery needs its own ID, retained unchanged when an exchange is retried. */
    public record Event(UUID id, UUID playerId, String kind, JsonObject body) {
        public Event {
            Objects.requireNonNull(id); Objects.requireNonNull(playerId); Objects.requireNonNull(kind);
            body = Objects.requireNonNull(body).deepCopy();
        }
        @Override public JsonObject body() { return body.deepCopy(); }
    }
    public record RoutedEvent(String workerId, Event event) {
        public RoutedEvent {
            if (workerId == null || !workerId.matches("[A-Za-z0-9_-]{1,64}"))
                throw new IllegalArgumentException("Invalid chat worker identity");
            Objects.requireNonNull(event);
        }
    }
    public record WorkerExchange(List<Event> upstream, List<UUID> acknowledgments) {
        public WorkerExchange { upstream = batch(upstream); acknowledgments = batch(acknowledgments); }
    }
    public record WorkerInbox(List<Event> events) {
        public WorkerInbox { events = batch(events); }
    }
    public record TownyExchange(List<RoutedEvent> downstream, List<UUID> acknowledgments) {
        public TownyExchange { downstream = batch(downstream); acknowledgments = batch(acknowledgments); }
    }
    public record TownyInbox(List<RoutedEvent> events) {
        public TownyInbox { events = batch(events); }
    }
    private static <T> List<T> batch(List<T> values) {
        if (values == null || values.size() > MAX_BATCH) throw new IllegalArgumentException("Invalid chat batch size");
        return List.copyOf(values);
    }
}
