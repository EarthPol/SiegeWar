package com.earthpol.siege.fixture;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.GameProfileRequestEvent;
import com.velocitypowered.api.util.GameProfile;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

/** Never include this local test fixture in a production proxy. */
public final class LoopbackIdentityFixture {
    private static final String BOT_SKIN_URL = "http://textures.minecraft.net/texture/292009a4925b58f02c77dadc3ecef07ea4c7472f64e0fdc32ce5522489362680";
    private static final Set<String> PLAYERS = Set.of("SiegeAlice", "SiegeBob", "SiegeDefender");
    private static final Set<String> ALLOWED = allowed();

    private static Set<String> allowed() {
        String configured = System.getenv("SIEGE_FIXTURE_PLAYERS");
        if (configured == null) return PLAYERS;
        Set<String> result = Set.copyOf(java.util.Arrays.asList(configured.split(",")));
        if (result.isEmpty() || !PLAYERS.containsAll(result))
            throw new IllegalArgumentException("Fixture identities must be a subset of the fixed disposable accounts");
        return result;
    }

    @Subscribe
    public void login(PreLoginEvent event) {
        if (!"LOCALHOST_DISPOSABLE_ONLY".equals(System.getenv("SIEGE_FIXTURE_MODE"))) return;
        if (event.getConnection().getRemoteAddress().getAddress().isLoopbackAddress()
                && ALLOWED.contains(event.getUsername())) {
            event.setResult(PreLoginEvent.PreLoginComponentResult.forceOfflineMode());
        } else {
            event.setResult(PreLoginEvent.PreLoginComponentResult.denied(
                    net.kyori.adventure.text.Component.text("Local test identities only")));
        }
    }

    /** A complete default-skin fixture profile avoids Mojang lookups for nonexistent offline accounts. */
    @Subscribe
    public void defaultBotTextures(GameProfileRequestEvent event) {
        if (!"LOCALHOST_DISPOSABLE_ONLY".equals(System.getenv("SIEGE_FIXTURE_MODE"))
                || !ALLOWED.equals(Set.of("SiegeAlice", "SiegeBob"))
                || !event.getConnection().getRemoteAddress().getAddress().isLoopbackAddress()
                || !ALLOWED.contains(event.getUsername())) return;
        GameProfile profile = event.getGameProfile();
        if (!profile.getId().equals(GameProfile.forOfflinePlayer(event.getUsername()).getId())) return;
        String json = "{\"timestamp\":"+System.currentTimeMillis()+",\"profileId\":\"" + profile.getUndashedId()
                + "\",\"profileName\":\"" + profile.getName() + "\",\"textures\":{\"SKIN\":{\"url\":\""+BOT_SKIN_URL+"\"}}}";
        String encoded = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        var properties = new java.util.ArrayList<>(profile.getProperties());
        properties.removeIf(property -> property.getName().equals("textures"));
        properties.add(new GameProfile.Property("textures", encoded, ""));
        event.setGameProfile(profile.withProperties(properties));
        System.out.println("[siege-bot-profile] player="+profile.getName()+" offlineUuid="+profile.getId()+" skinPresent=true");
    }
}
