package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Immutable coordinator snapshots keep completion and command selection off network and disk. */
final class BridgeCommandUi {
    static final int PAGE_SIZE = 6;
    private volatile List<Protocol.SiegeView> sieges = List.of();
    private volatile List<String> regions = List.of();
    private final Map<String, UUID> selections = new ConcurrentHashMap<>();

    synchronized void publish(List<Protocol.SiegeView> views) { sieges = List.copyOf(views); }
    synchronized void observed(Protocol.SiegeView view) {
        var updated = new ArrayList<>(sieges);
        updated.removeIf(previous -> previous.definition().siegeId().equals(view.definition().siegeId()));
        updated.add(view); sieges = List.copyOf(updated);
    }
    void regions(List<String> values) { regions = values.stream().distinct().sorted().toList(); }
    List<String> regions() { return regions; }
    void forget(String viewer) { selections.remove(viewer); }
    List<Protocol.SiegeView> listed(boolean all) {
        return sieges.stream().filter(view -> all || active(view))
                .sorted(Comparator.comparingLong((Protocol.SiegeView view) -> view.definition().snapshot().capturedAtMillis()).reversed()
                        .thenComparing(view -> view.definition().siegeId())).toList();
    }
    Optional<Protocol.SiegeView> view(UUID id) { return sieges.stream().filter(view -> view.definition().siegeId().equals(id)).findFirst(); }
    void select(String viewer, UUID id) { selections.put(viewer, id); }
    boolean selected(String viewer, UUID id) { return id.equals(selections.get(viewer)); }

    UUID resolve(String viewer, String token, String operation) {
        if (token != null && !Set.of("current", "selected").contains(token.toLowerCase(Locale.ROOT))) {
            try { return UUID.fromString(token); } catch (IllegalArgumentException ignored) { }
            var exact = sieges.stream().filter(view -> eligible(view, operation)).filter(view -> name(view).equalsIgnoreCase(token)).toList();
            var matches = exact.isEmpty() && token.length() >= 4
                    ? sieges.stream().filter(view -> view.definition().siegeId().toString().startsWith(token.toLowerCase(Locale.ROOT))).toList() : exact;
            if (matches.size() == 1) return matches.getFirst().definition().siegeId();
            throw new SelectionRequired(matches.isEmpty() ? "No siege matches '" + token + "'. Choose one below."
                    : "Several sieges match '" + token + "'. Choose one below.");
        }
        UUID selected = selections.get(viewer);
        var current = view(selected).orElse(null);
        if (selected != null) {
            // A declaration may be queued before the next published list. Never switch to another siege.
            if (current == null) return selected;
            if (!eligible(current, operation)) throw new SelectionRequired("Your selected siege cannot use '" + operation + "' in its current state. Choose another below.");
            return selected;
        }
        var candidates = sieges.stream().filter(BridgeCommandUi::active).filter(view -> eligible(view, operation)).toList();
        if (candidates.size() == 1) return candidates.getFirst().definition().siegeId();
        throw new SelectionRequired(candidates.isEmpty() ? "No siege is available for '" + operation + "'. Use /stb list all for finished sieges."
                : "Choose a siege below, or enter its town name or UUID prefix.");
    }

    List<String> targets(String viewer, String operation, String prefix) {
        List<String> values = new ArrayList<>();
        var candidates = sieges.stream().filter(view -> eligible(view, operation)).toList();
        UUID selected = selections.get(viewer);
        if (candidates.stream().anyMatch(view -> view.definition().siegeId().equals(selected))) values.add("current");
        for (var view : candidates) {
            String name = name(view);
            if (candidates.stream().filter(other -> name(other).equalsIgnoreCase(name)).count() == 1) values.add(name);
            values.add(view.definition().siegeId().toString());
        }
        return matching(values, prefix);
    }
    static List<String> matching(Collection<String> values, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        return values.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(lower)).distinct().sorted(String.CASE_INSENSITIVE_ORDER).limit(80).toList();
    }
    static String name(Protocol.SiegeView view) { return view.definition().townName().replaceAll("\\s+", "_"); }
    static boolean active(Protocol.SiegeView view) { return view.lifecycle() != Protocol.Lifecycle.CLOSED; }
    static boolean eligible(Protocol.SiegeView view, String operation) {
        return switch (operation) {
            case "status" -> true;
            case "region" -> view.lifecycle() == Protocol.Lifecycle.DECLARED;
            case "retry" -> view.lifecycle() == Protocol.Lifecycle.PROVISIONING_FAILED;
            case "recover" -> view.lifecycle() == Protocol.Lifecycle.RECOVERY_REQUIRED;
            case "enter", "grant" -> joinable(view);
            case "battle" -> joinable(view) && (view.runtimeState() == null || view.runtimeState().phase() == com.earthpol.siege.runtime.core.SiegeEngine.Phase.PREPARATION
                    || view.runtimeState().phase() == com.earthpol.siege.runtime.core.SiegeEngine.Phase.INTERMISSION);
            case "cancel" -> active(view) && view.lifecycle() != Protocol.Lifecycle.OUTCOME_RECORDED && view.lifecycle() != Protocol.Lifecycle.CANCEL_REQUESTED;
            default -> active(view);
        };
    }
    static boolean joinable(Protocol.SiegeView view) {
        return (view.lifecycle() == Protocol.Lifecycle.READY || view.lifecycle() == Protocol.Lifecycle.ACTIVE)
                && view.cleanupStatus() == Protocol.CleanupStatus.NOT_READY && view.cancellation() == null
                && (view.runtimeState() == null || view.runtimeState().phase() != com.earthpol.siege.runtime.core.SiegeEngine.Phase.RETURN_ONLY);
    }
    static String readable(Object value) { return value.toString().toLowerCase(Locale.ROOT).replace('_', ' '); }
    static Component title(String text) { return SiegeMessages.prefix(Component.text(text, NamedTextColor.GOLD)); }
    static Component error(String text) { return SiegeMessages.prefix(Component.text(text, NamedTextColor.RED)); }
    static Component run(String label, String command, String explanation) { return button(label, ClickEvent.runCommand(command), explanation); }
    static Component suggest(String label, String command, String explanation) { return button(label, ClickEvent.suggestCommand(command), explanation); }
    static Component copy(UUID id) { return button("Copy UUID", ClickEvent.copyToClipboard(id.toString()), id + "\nCopy to your clipboard"); }
    private static Component button(String label, ClickEvent click, String explanation) {
        return Component.text("[" + label + "]", NamedTextColor.AQUA).clickEvent(click).hoverEvent(HoverEvent.showText(Component.text(explanation)));
    }
    static final class SelectionRequired extends IllegalArgumentException { SelectionRequired(String message) { super(message); } }
}
