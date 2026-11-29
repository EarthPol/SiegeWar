package com.earthpol.siege.towny;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Stores identical claim permission profiles once, while accepting expanded declaration records. */
public final class TownyProjectionAdapter implements TypeAdapterFactory {
    @Override public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
        if (type.getRawType() != TownyContext.Projection.class) return null;
        @SuppressWarnings("unchecked") TypeAdapter<T> adapter = (TypeAdapter<T>) new Adapter(gson);
        return adapter;
    }

    /** The original shape remains available for durable command fingerprints across an upgrade. */
    public static JsonElement legacyJson(TownyContext.Projection value, Gson gson) {
        return gson.toJsonTree(new Expanded(value.siegeId(), value.revision(), value.capturedAtMillis(),
                value.claims(), value.towns(), value.nations(), value.residents(), value.settings(), value.messages()));
    }

    private record Expanded(UUID siegeId, long revision, long capturedAtMillis, List<TownyContext.Claim> claims,
                            List<TownyContext.Town> towns, List<TownyContext.Nation> nations,
                            List<TownyContext.Resident> residents, TownyContext.Settings settings,
                            Map<String, String> messages) { }

    private record Profile(UUID townId, UUID ownerId, int size, String plotType,
                           TownyContext.Permissions permissions, Set<UUID> trusted, boolean peaceful,
                           boolean pvp, boolean fire, boolean explosions,
                           Map<UUID, Map<TownyContext.Action, Boolean>> overrides, Set<String> allowedBlocks,
                           Set<String> switchMaterials, Set<String> itemUseMaterials) {
        static Profile of(TownyContext.Claim value) {
            return new Profile(value.townId(), value.ownerId(), value.size(), value.plotType(), value.permissions(),
                    value.trusted(), value.peaceful(), value.pvp(), value.fire(), value.explosions(), value.overrides(),
                    value.allowedBlocks(), value.switchMaterials(), value.itemUseMaterials());
        }
        TownyContext.Claim claim(int minX, int minZ) {
            return new TownyContext.Claim(townId, ownerId, minX, minZ, size, plotType, permissions, trusted,
                    peaceful, pvp, fire, explosions, overrides, allowedBlocks, switchMaterials, itemUseMaterials);
        }
    }

    private record PendingClaim(TownyContext.Claim expanded, int minX, int minZ, int profile) { }

    private static final class Adapter extends TypeAdapter<TownyContext.Projection> {
        private final TypeAdapter<UUID> uuid;
        private final TypeAdapter<Profile> profile;
        private final TypeAdapter<TownyContext.Claim> claim;
        private final TypeAdapter<List<Profile>> profiles;
        private final TypeAdapter<List<TownyContext.Town>> towns;
        private final TypeAdapter<List<TownyContext.Nation>> nations;
        private final TypeAdapter<List<TownyContext.Resident>> residents;
        private final TypeAdapter<TownyContext.Settings> settings;
        private final TypeAdapter<Map<String, String>> messages;

        Adapter(Gson gson) {
            uuid = gson.getAdapter(UUID.class);
            profile = gson.getAdapter(Profile.class);
            claim = gson.getAdapter(TownyContext.Claim.class);
            profiles = gson.getAdapter(new TypeToken<List<Profile>>() { });
            towns = gson.getAdapter(new TypeToken<List<TownyContext.Town>>() { });
            nations = gson.getAdapter(new TypeToken<List<TownyContext.Nation>>() { });
            residents = gson.getAdapter(new TypeToken<List<TownyContext.Resident>>() { });
            settings = gson.getAdapter(TownyContext.Settings.class);
            messages = gson.getAdapter(new TypeToken<Map<String, String>>() { });
        }

        @Override public void write(JsonWriter out, TownyContext.Projection value) throws IOException {
            if (value == null) { out.nullValue(); return; }
            var indices = new LinkedHashMap<Profile, Integer>();
            var references = new ArrayList<Integer>(value.claims().size());
            for (TownyContext.Claim entry : value.claims()) {
                Profile key = Profile.of(entry);
                references.add(indices.computeIfAbsent(key, ignored -> indices.size()));
            }
            out.beginObject();
            out.name("siegeId"); uuid.write(out, value.siegeId());
            out.name("revision").value(value.revision());
            out.name("capturedAtMillis").value(value.capturedAtMillis());
            out.name("claimFormat").value(1);
            out.name("claimProfiles").beginArray();
            for (Profile entry : indices.keySet()) profile.write(out, entry);
            out.endArray();
            out.name("claims").beginArray();
            for (int i = 0; i < value.claims().size(); i++) {
                TownyContext.Claim entry = value.claims().get(i);
                out.beginObject().name("minX").value(entry.minX()).name("minZ").value(entry.minZ())
                        .name("profile").value(references.get(i)).endObject();
            }
            out.endArray();
            out.name("towns"); towns.write(out, value.towns());
            out.name("nations"); nations.write(out, value.nations());
            out.name("residents"); residents.write(out, value.residents());
            out.name("settings"); settings.write(out, value.settings());
            out.name("messages"); messages.write(out, value.messages());
            out.endObject();
        }

        @Override public TownyContext.Projection read(JsonReader in) throws IOException {
            if (in.peek() == JsonToken.NULL) { in.nextNull(); return null; }
            UUID siegeId = null;
            long revision = 0, capturedAtMillis = 0;
            Integer format = null;
            List<Profile> profileValues = null;
            List<PendingClaim> pending = null;
            List<TownyContext.Town> townValues = null;
            List<TownyContext.Nation> nationValues = null;
            List<TownyContext.Resident> residentValues = null;
            TownyContext.Settings settingValues = null;
            Map<String, String> messageValues = null;
            in.beginObject();
            while (in.hasNext()) {
                switch (in.nextName()) {
                    case "siegeId" -> siegeId = uuid.read(in);
                    case "revision" -> revision = in.nextLong();
                    case "capturedAtMillis" -> capturedAtMillis = in.nextLong();
                    case "claimFormat" -> format = in.nextInt();
                    case "claimProfiles" -> profileValues = profiles.read(in);
                    case "claims" -> pending = readClaims(in);
                    case "towns" -> townValues = towns.read(in);
                    case "nations" -> nationValues = nations.read(in);
                    case "residents" -> residentValues = residents.read(in);
                    case "settings" -> settingValues = settings.read(in);
                    case "messages" -> messageValues = messages.read(in);
                    default -> in.skipValue();
                }
            }
            in.endObject();
            if (format != null && format != 1) throw new JsonParseException("Unsupported Towny claim format");
            if ((format != null) != (profileValues != null))
                throw new JsonParseException("Incomplete Towny claim profile table");
            if (pending == null) throw new JsonParseException("Missing Towny claims");
            if (profileValues != null) {
                var canonical = new ArrayList<Profile>(profileValues.size());
                for (Profile entry : profileValues) {
                    if (entry == null) throw new JsonParseException("Missing Towny claim profile");
                    canonical.add(Profile.of(entry.claim(0, 0)));
                }
                profileValues = canonical;
            }
            var claimValues = new ArrayList<TownyContext.Claim>(pending.size());
            for (PendingClaim entry : pending) {
                if (entry.expanded() != null) {
                    if (format != null) throw new JsonParseException("Mixed expanded and referenced Towny claims");
                    claimValues.add(entry.expanded());
                } else {
                    if (profileValues == null || entry.profile() < 0 || entry.profile() >= profileValues.size())
                        throw new JsonParseException("Invalid Towny claim profile reference");
                    Profile selected = profileValues.get(entry.profile());
                    if (selected == null) throw new JsonParseException("Missing Towny claim profile");
                    claimValues.add(selected.claim(entry.minX(), entry.minZ()));
                }
            }
            return new TownyContext.Projection(siegeId, revision, capturedAtMillis, claimValues, townValues,
                    nationValues, residentValues, settingValues, messageValues);
        }

        private List<PendingClaim> readClaims(JsonReader in) throws IOException {
            var values = new ArrayList<PendingClaim>();
            in.beginArray();
            while (in.hasNext()) {
                JsonObject entry = JsonParser.parseReader(in).getAsJsonObject();
                if (entry.has("profile")) {
                    if (!entry.has("minX") || !entry.has("minZ"))
                        throw new JsonParseException("Missing Towny claim coordinates");
                    values.add(new PendingClaim(null, exactInt(entry.get("minX")),
                            exactInt(entry.get("minZ")), exactInt(entry.get("profile"))));
                } else values.add(new PendingClaim(claim.fromJsonTree(entry), 0, 0, -1));
            }
            in.endArray();
            return values;
        }

        private int exactInt(JsonElement value) {
            try {
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
                    throw new JsonParseException("Towny claim reference and coordinates must be integers");
                return value.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException exception) {
                throw new JsonParseException("Towny claim reference or coordinate is outside integer bounds", exception);
            }
        }
    }
}
