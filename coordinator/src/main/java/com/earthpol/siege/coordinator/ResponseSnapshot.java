package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.google.gson.JsonParseException;
import com.google.gson.TypeAdapter;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Exact replay JSON is cold history, not another live copy of every Towny graph. */
@JsonAdapter(ResponseSnapshot.Adapter.class)
final class ResponseSnapshot {
    private final byte[] gzip;
    private final boolean legacy;

    private ResponseSnapshot(byte[] gzip, boolean legacy) { this.gzip = gzip; this.legacy = legacy; }

    boolean legacy() { return legacy; }

    static ResponseSnapshot capture(Protocol.Response response) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var writer = new OutputStreamWriter(new GZIPOutputStream(bytes), StandardCharsets.UTF_8)) {
            Protocol.JSON.toJson(response, Protocol.Response.class, writer);
        }
        return new ResponseSnapshot(bytes.toByteArray(), false);
    }

    Protocol.Response response() throws IOException {
        try (var reader = new InputStreamReader(new GZIPInputStream(new ByteArrayInputStream(gzip)), StandardCharsets.UTF_8)) {
            Protocol.Response response = Protocol.JSON.fromJson(reader, Protocol.Response.class);
            if (response == null || reader.read() != -1) throw new IOException("Invalid replay response");
            return response;
        } catch (JsonParseException exception) {
            throw new IOException("Invalid replay response", exception);
        }
    }

    /** Legacy response objects migrate token by token, without retaining their expanded data tree. */
    static final class Adapter extends TypeAdapter<ResponseSnapshot> {
        @Override public void write(JsonWriter writer, ResponseSnapshot value) throws IOException {
            writer.beginObject().name("gzip").value(Base64.getEncoder().encodeToString(value.gzip)).endObject();
        }

        @Override public ResponseSnapshot read(JsonReader reader) throws IOException {
            reader.beginObject();
            if (!reader.hasNext()) throw new IOException("Missing replay response");
            String first = reader.nextName();
            if (first.equals("gzip")) {
                byte[] compressed;
                try { compressed = Base64.getDecoder().decode(reader.nextString()); }
                catch (IllegalArgumentException exception) { throw new IOException("Invalid compressed replay response", exception); }
                if (reader.hasNext()) throw new IOException("Unexpected compressed replay field");
                reader.endObject();
                // The enclosing ledger checksum protects the compressed bytes. Validate the header here;
                // inflate the body only when an old command is actually retried.
                try (var ignored = new GZIPInputStream(new ByteArrayInputStream(compressed))) { }
                return new ResponseSnapshot(compressed, false);
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (var writer = new JsonWriter(new OutputStreamWriter(new GZIPOutputStream(bytes), StandardCharsets.UTF_8))) {
                writer.beginObject().name(first);
                copy(reader, writer);
                while (reader.hasNext()) { writer.name(reader.nextName()); copy(reader, writer); }
                writer.endObject();
            }
            reader.endObject();
            return new ResponseSnapshot(bytes.toByteArray(), true);
        }

        private static void copy(JsonReader reader, JsonWriter writer) throws IOException {
            switch (reader.peek()) {
                case BEGIN_OBJECT -> {
                    reader.beginObject(); writer.beginObject();
                    while (reader.hasNext()) { writer.name(reader.nextName()); copy(reader, writer); }
                    reader.endObject(); writer.endObject();
                }
                case BEGIN_ARRAY -> {
                    reader.beginArray(); writer.beginArray();
                    while (reader.hasNext()) copy(reader, writer);
                    reader.endArray(); writer.endArray();
                }
                case STRING -> writer.value(reader.nextString());
                case NUMBER -> writer.jsonValue(reader.nextString());
                case BOOLEAN -> writer.value(reader.nextBoolean());
                case NULL -> { reader.nextNull(); writer.nullValue(); }
                default -> throw new IOException("Invalid replay JSON token: " + reader.peek());
            }
        }
    }
}
