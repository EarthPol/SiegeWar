package com.earthpol.siege.transfer.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.IllegalFormatException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The original SiegeWar language resources are the single source of message text and styling. */
public final class SiegeMessages {
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final Map<String, Map<String, String>> CATALOGS = load();
    private SiegeMessages() { }

    /** Call during plugin enablement, before player ticks. All resources are eagerly read once. */
    public static void initialize() { }
    public static Set<String> locales() { return CATALOGS.keySet(); }
    public static Map<String, String> catalog() { return catalog("en-US"); }
    public static Map<String, String> catalog(String locale) {
        String normalized = locale == null ? "en-us" : locale.replace('_', '-').toLowerCase(Locale.ROOT);
        return CATALOGS.getOrDefault(normalized, CATALOGS.get("en-us"));
    }
    public static Component text(String key, Map<String, String> overrides, Object... args) {
        return localizedText("en-US", key, overrides, args);
    }
    public static Component localizedText(String locale, String key, Map<String, String> overrides, Object... args) {
        String normalized = locale == null ? "en-us" : locale.replace('_', '-').toLowerCase(Locale.ROOT);
        String template = overrides == null ? null : overrides.get(normalized + ":" + key);
        if (template == null && overrides != null) {
            template = overrides.get(key);
            // Exporting the default English catalog must not mask another player's bundled locale.
            if (template != null && !normalized.equals("en-us") && template.equals(catalog().get(key))) template = null;
        }
        if (template == null) template = catalog(locale).getOrDefault(key, catalog().getOrDefault(key, key));
        try { if (args.length > 0) template = String.format(Locale.ROOT, template, args); }
        catch (IllegalFormatException malformed) { template = catalog().getOrDefault(key, key); if (args.length > 0) template = String.format(Locale.ROOT, template, args); }
        return legacy(template);
    }
    public static Component legacy(String text) { return LEGACY.deserialize(text.replace('\u00a7', '&')); }
    public static Component message(String key, Map<String, String> overrides, Object... args) {
        return prefix(text(key, overrides, args), overrides);
    }
    public static Component localizedMessage(String locale, String key, Map<String, String> overrides, Object... args) {
        return prefix(localizedText(locale, key, overrides, args), overrides);
    }
    public static Component prefix(Component body) { return prefix(body, Map.of()); }
    public static Component prefix(Component body, Map<String, String> overrides) {
        return Component.empty().append(text("siegewar_plugin_prefix", overrides))
                .append(Component.empty().color(NamedTextColor.WHITE).append(body));
    }
    public static void send(CommandSender sender, String message) { sender.sendMessage(prefix(legacy(message))); }
    public static void send(CommandSender sender, Component message) { sender.sendMessage(prefix(message)); }
    public static void sendError(CommandSender sender, String message) {
        sender.sendMessage(prefix(Component.empty().color(NamedTextColor.RED).append(legacy(message))));
    }

    private static Map<String, Map<String, String>> load() {
        var result = new HashMap<String, Map<String, String>>();
        try (var stream = SiegeMessages.class.getResourceAsStream("/siege-ui/locales.txt")) {
            if (stream == null) throw new IllegalStateException("SiegeWar language catalog index is missing");
            var locales = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).lines().toList();
            for (String locale : locales) {
                try (var language = SiegeMessages.class.getResourceAsStream("/siege-ui/lang/" + locale + ".yml")) {
                    if (language == null) throw new IllegalStateException("SiegeWar language catalog is missing: " + locale);
                    var yaml = YamlConfiguration.loadConfiguration(new InputStreamReader(language, StandardCharsets.UTF_8));
                    var values = new LinkedHashMap<String, String>();
                    for (String key : yaml.getKeys(true)) if (yaml.isString(key)) values.put(key, yaml.getString(key));
                    result.put(locale.toLowerCase(Locale.ROOT), Map.copyOf(values));
                }
            }
        } catch (java.io.IOException error) { throw new IllegalStateException("Cannot load SiegeWar language catalogs", error); }
        if (!result.containsKey("en-us")) throw new IllegalStateException("The original English SiegeWar catalog is missing");
        return Map.copyOf(result);
    }
}
