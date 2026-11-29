package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import com.earthpol.siege.towny.TownyContext;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Presentation observes immutable battle checkpoints; it never changes scoring, admission or custody. */
public final class BattlePresentation {
    private static final Map<UUID, View> VIEWS = new ConcurrentHashMap<>();
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();
    private static JavaPlugin plugin;
    private BattlePresentation() { }

    public static void initialize(JavaPlugin owner) { plugin = java.util.Objects.requireNonNull(owner); }

    public static void update(Player player, Protocol.Definition definition, TownyContext.Projection context,
                              State previous, State current, long now) {
        BackendScheduler.requirePlayer(player);
        View view = VIEWS.computeIfAbsent(player.getUniqueId(), ignored -> new View(current.spec().siegeId()));
        if (!view.siege.equals(current.spec().siegeId())) { remove(player); view = new View(current.spec().siegeId()); VIEWS.put(player.getUniqueId(), view); }
        Map<String, String> messages = context == null ? Map.of() : context.messages();
        TownyContext.Resident resident = context == null ? null : context.residents().stream()
                .filter(value -> value.id().equals(player.getUniqueId())).findFirst().orElse(null);
        boolean notifications = resident == null || resident.notifications();
        // A player's first update must not replay historical transitions from before their arrival.
        State before = view.last == null ? current : view.last;
        for (Notice notice : notices(player.getUniqueId(), definition, before, current, now))
            if (notifications || notice.key().startsWith("msg_siege_war_banner_control_session_"))
                player.sendMessage(SiegeMessages.localizedMessage(player.getLocale(), notice.key(), messages, notice.args()));
        Capture capture = capture(current, player.getUniqueId());
        if (resident == null || resident.bossBars()) updateBars(player, view, messages, current, capture, now);
        else hideBars(player, view);
        if (resident == null || resident.hud()) updateHud(player, view, definition, context, messages, current, now);
        else removeHud(player, view);
        view.last = current;
    }

    /** Invoke only after an accepted unique death, with the score actually awarded by the engine. */
    public static void death(Player viewer, Protocol.Definition definition, TownyContext.Projection context,
                             UUID deathId, String deadName, String killerName, Side deadSide, int actualPoints) {
        BackendScheduler.requirePlayer(viewer);
        if (deadSide == Side.NONE || actualPoints < 0) return;
        View view = VIEWS.computeIfAbsent(viewer.getUniqueId(), ignored -> new View(definition.siegeId()));
        if (!view.siege.equals(definition.siegeId()) || !view.deaths.add(deathId)) return;
        if (context != null && context.residents().stream().anyMatch(resident -> resident.id().equals(viewer.getUniqueId()) && !resident.notifications())) return;
        String key = "msg_siege_war_" + (deadSide == Side.ATTACKERS ? "attacker" : "defender")
                + (killerName == null ? "_death" : "_killed_by_player");
        Object[] args = killerName == null ? new Object[]{definition.townName(), deadName, actualPoints}
                : new Object[]{definition.townName(), deadName, killerName, actualPoints};
        viewer.sendMessage(SiegeMessages.localizedMessage(viewer.getLocale(), key, context == null ? Map.of() : context.messages(), args));
    }

    public static void remove(Player player) {
        BackendScheduler.requirePlayer(player);
        View view = VIEWS.remove(player.getUniqueId());
        if (view != null) { hideBars(player, view); removeHud(player, view); }
    }

    static List<Notice> notices(UUID player, Protocol.Definition definition, State before, State after, long now) {
        var messages = new ArrayList<Notice>();
        if (before.phase() != Phase.BATTLE && after.phase() == Phase.BATTLE)
            messages.add(new Notice("msg_war_siege_battle_session_started"));
        for (Result result : after.results()) if (before.results().stream().noneMatch(old -> old.resultId().equals(result.resultId()))) {
            messages.add(new Notice("msg_war_siege_battle_session_ended_with_battles"));
            String side = result.balanceAdjustment() > 0 ? "attacker" : result.balanceAdjustment() < 0 ? "defender" : "draw";
            messages.add(new Notice("msg_war_siege_battle_session_ended_" + side + "_result", definition.townName(),
                    result.balanceAdjustment() > 0 ? "+" + result.balanceAdjustment() : Integer.toString(result.balanceAdjustment())));
        }
        Capture oldCapture = capture(before, player), newCapture = capture(after, player);
        if (newCapture != null && (oldCapture == null || newCapture.startedAtMillis() != oldCapture.startedAtMillis())) {
            messages.add(new Notice("msg_siege_war_banner_control_session_started", (int) definition.captureRadius(), time(Math.max(0, newCapture.completesAtMillis() - now))));
        }
        if (oldCapture != null && newCapture == null && after.phase() == Phase.BATTLE) {
            boolean captured = after.controllers().stream().anyMatch(controller -> controller.playerId().equals(player));
            messages.add(new Notice(captured ? "msg_siege_war_banner_control_session_success" : "msg_siege_war_banner_control_session_failure"));
        }
        if (after.controllingSide() != Side.NONE && after.controllingSide() != before.controllingSide()) {
            boolean reversal = before.controllingSide() != Side.NONE;
            String side = after.controllingSide() == Side.ATTACKERS ? "attacker" : "defender";
            messages.add(new Notice("msg_siege_war_banner_control_" + (reversal ? "reversed" : "gained") + "_by_" + side, definition.townName()));
            if (reversal && after.spec().rules().reversalBonusEnabled()) messages.add(new Notice("msg_siege_war_banner_control_reversal_bonus",
                    String.format(java.util.Locale.ROOT, "%.2f", after.reversals() * after.spec().rules().reversalBonusFactor())));
        }
        for (Side side : List.of(Side.ATTACKERS, Side.DEFENDERS)) {
            boolean threatened = side != after.controllingSide() && after.captures().stream().anyMatch(value -> value.side() == side);
            boolean previously = side != before.controllingSide() && before.captures().stream().anyMatch(value -> value.side() == side);
            if (threatened && !previously) messages.add(new Notice("msg_siege_war_" + (side == Side.ATTACKERS ? "attacking" : "defending") + "_troops_at_siege_banner", definition.townName()));
        }
        return List.copyOf(messages);
    }

    private static void updateBars(Player player, View view, Map<String, String> messages, State state, Capture capture, long now) {
        if (state.phase() == Phase.BATTLE && state.battle() != null) {
            Component name = SiegeMessages.localizedText(player.getLocale(), "bossbar_msg_battle_time_remaining", messages, time(state.battle().endsAtMillis() - now));
            float progress = fraction(state.battle().endsAtMillis() - now, state.battle().endsAtMillis() - state.battle().startsAtMillis());
            if (view.battle == null) { view.battle = BossBar.bossBar(name, progress, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS); player.showBossBar(view.battle); }
            else view.battle.name(name).progress(progress);
        } else if (view.battle != null) { player.hideBossBar(view.battle); view.battle = null; }
        if (capture != null && state.phase() == Phase.BATTLE) {
            Component name = SiegeMessages.localizedText(player.getLocale(), "msg_siege_war_banner_control_remaining_session_time", messages, time(capture.completesAtMillis() - now));
            Component colored = Component.empty().color(captureColor(messages)).append(name);
            float progress = 1 - fraction(capture.completesAtMillis() - now, capture.completesAtMillis() - capture.startedAtMillis());
            if (view.capture == null) { view.capture = BossBar.bossBar(colored, progress, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS); player.showBossBar(view.capture); }
            else view.capture.name(colored).progress(progress);
        } else if (view.capture != null) { player.hideBossBar(view.capture); view.capture = null; }
    }

    static List<Component> hudLines(Protocol.Definition definition, TownyContext.Projection context, State state, long now) {
        Map<String, String> messages = context == null ? Map.of() : context.messages();
        String defender = context == null ? definition.townName() : context.nations().stream().filter(nation -> nation.id().equals(definition.defendingNationId()))
                .map(TownyContext.Nation::name).findFirst().orElse(definition.townName());
        String mode = definition.modeId().substring(definition.modeId().indexOf(':') + 1);
        String type = messages.getOrDefault("siege_type." + definition.modeId(), SiegeMessages.catalog().getOrDefault("siege_type_" + mode, mode.replace('_', ' ')));
        var lines = new ArrayList<Component>();
        lines.add(line("hud_siege_type", messages, Component.text(type)));
        lines.add(line("hud_attackers", messages, Component.text(definition.attackerName())));
        lines.add(line("hud_defenders", messages, Component.text(defender)));
        lines.add(line("hud_siege_balance", messages, Component.text(state.siegeBalance())));
        lines.add(line("hud_siege_progress", messages, Component.text(state.battlesCompleted() + "/" + state.spec().rules().requiredBattleSessions())));
        lines.add(line("hud_siege_status", messages, state.phase() == Phase.RECOVERY_REQUIRED ? Component.text("Awaiting recovery") : state.cancellationId() != null ? Component.text("Cancelled") : state.phase() == Phase.RETURN_ONLY
                ? SiegeMessages.text("siege_lore_winner", messages).append(Component.text(": ")).append(side(state.results().isEmpty() ? Side.NONE : state.results().getLast().winner(), messages))
                : SiegeMessages.text("siege_status_in_progress", messages)));
        lines.add(line("hud_warchest", messages, Component.text(messages.getOrDefault("siege_ui.war_chest", String.format(java.util.Locale.ROOT, "%.2f", definition.warChestMinor() / 100.0)))));
        lines.add(line("hud_banner_control", messages, side(state.controllingSide(), messages).append(Component.text(state.controllingSide() == Side.NONE ? "" : " (" + state.controllers().size() + ")"))));
        lines.add(line("hud_battle_attacker_points", messages, Component.text(state.attackerPoints())));
        lines.add(line("hud_battle_defender_points", messages, Component.text(state.defenderPoints())));
        lines.add(line("hud_battle_time_remaining", messages, Component.text(state.phase() == Phase.BATTLE && state.battle() != null ? time(state.battle().endsAtMillis() - now) : "—")));
        return List.copyOf(lines);
    }

    private static void updateHud(Player player, View view, Protocol.Definition definition, TownyContext.Projection context,
                                  Map<String, String> messages, State state, long now) {
        if (plugin == null) throw new IllegalStateException("Siege presentation must be initialized during enablement");
        if (view.hud == null) view.hud = new Hud(player);
        Hud hud = view.hud;
        if (hud.closed) return;
        // Do not continually overwrite a scoreboard another plugin deliberately installed.
        if (hud.installed && player.getScoreboard() != hud.board) return;
        List<String> rows = hudLines(definition, context, state, now).stream().map(LEGACY::serialize).toList();
        hud.pending.set(new HudFrame(SiegeMessages.text("hud_title", messages, definition.townName()), rows));
        scheduleHud(hud);
    }

    private static void scheduleHud(Hud hud) {
        if (!hud.closed && hud.queued.compareAndSet(false, true)) BackendScheduler.global(plugin, () -> flushHud(hud));
    }

    /** Canvas scoreboard mutation APIs require the global scheduler, even for a private scoreboard. */
    private static void flushHud(Hud hud) {
        BackendScheduler.requireGlobal();
        try {
            HudFrame frame = hud.pending.getAndSet(null);
            if (hud.closed || frame == null) return;
            if (hud.board == null) {
                var manager = Bukkit.getScoreboardManager();
                if (manager == null) return;
                hud.board = manager.getNewScoreboard();
                hud.objective = hud.board.registerNewObjective(hud.objectiveName, Criteria.DUMMY, frame.title());
                hud.title = frame.title();
                hud.objective.setDisplaySlot(DisplaySlot.SIDEBAR);
            }
            if (!frame.rows().equals(hud.rows)) {
                for (int index = 0; index < frame.rows().size(); index++) {
                    String entry = frame.rows().get(index) + '\u00a7' + Integer.toHexString(index);
                    if (index < hud.entries.size() && hud.entries.get(index).equals(entry)) continue;
                    if (index < hud.entries.size()) { hud.board.resetScores(hud.entries.get(index)); hud.entries.set(index, entry); }
                    else hud.entries.add(entry);
                    hud.objective.getScore(entry).setScore(frame.rows().size() - index);
                }
                while (hud.entries.size() > frame.rows().size()) hud.board.resetScores(hud.entries.removeLast());
                hud.rows = frame.rows();
            }
            if (!frame.title().equals(hud.title)) { hud.objective.displayName(frame.title()); hud.title = frame.title(); }
            if (!hud.installed && hud.installQueued.compareAndSet(false, true)) BackendScheduler.player(plugin, hud.player, () -> {
                if (!hud.closed && !hud.installed) {
                    hud.previousBoard = hud.player.getScoreboard();
                    // Native setPlayerBoard has the opposite guard: it requires this player's owning region.
                    hud.player.setScoreboard(hud.board); hud.installed = true;
                }
            }, () -> { hud.closed = true; discardHud(hud); });
        } catch (RuntimeException failure) {
            hud.closed = true; hud.pending.set(null);
            plugin.getLogger().warning("Siege scoreboard disabled for this session: " + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            BackendScheduler.player(plugin, hud.player, () -> {
                if (hud.installed && hud.player.getScoreboard() == hud.board && hud.previousBoard != null)
                    hud.player.setScoreboard(hud.previousBoard);
                SiegeMessages.sendError(hud.player, "The siege scoreboard is unavailable. Battle timers and capture notifications remain active.");
                discardHud(hud);
            }, () -> discardHud(hud));
        } finally {
            hud.queued.set(false);
            if (!hud.closed && hud.pending.get() != null) scheduleHud(hud);
        }
    }

    private static Component line(String key, Map<String, String> messages, Component value) {
        return Component.empty().color(NamedTextColor.GRAY).append(SiegeMessages.text(key, messages)).appendSpace().append(value);
    }
    private static Component side(Side side, Map<String, String> messages) { return SiegeMessages.text(side == Side.ATTACKERS ? "msg_attackers" : side == Side.DEFENDERS ? "msg_defenders" : "msg_nobody", messages); }
    private static Capture capture(State state, UUID player) { return state.captures().stream().filter(value -> value.playerId().equals(player)).findFirst().orElse(null); }
    static float fraction(long remaining, long duration) { return (float) Math.max(0, Math.min(1, (double) remaining / Math.max(1, duration))); }
    static String time(long millis) { long seconds = Math.max(0, (millis + 999) / 1000); return String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60); }
    private static NamedTextColor captureColor(Map<String, String> messages) {
        NamedTextColor color = NamedTextColor.NAMES.value(messages.getOrDefault("banner_control.capturing_message_color", "yellow").toLowerCase(java.util.Locale.ROOT));
        return color == null ? NamedTextColor.YELLOW : color;
    }
    private static void hideBars(Player player, View view) {
        if (view.battle != null) player.hideBossBar(view.battle);
        if (view.capture != null) player.hideBossBar(view.capture);
        view.battle = null; view.capture = null;
    }
    private static void removeHud(Player player, View view) {
        Hud hud = view.hud; view.hud = null;
        if (hud == null) return;
        hud.closed = true; hud.pending.set(null);
        if (hud.installed && player.getScoreboard() == hud.board && hud.previousBoard != null) player.setScoreboard(hud.previousBoard);
        discardHud(hud);
    }
    private static void discardHud(Hud hud) {
        if (plugin != null && plugin.isEnabled()) BackendScheduler.global(plugin, () -> {
            if (hud.objective != null) { hud.objective.unregister(); hud.objective = null; }
            hud.board = null; hud.rows = List.of(); hud.entries.clear();
        });
    }
    record Notice(String key, Object... args) { }
    private static final class View {
        final UUID siege; final Set<UUID> deaths = new HashSet<>();
        State last; BossBar battle; BossBar capture; Hud hud;
        View(UUID siege) { this.siege = siege; }
    }
    private record HudFrame(Component title, List<String> rows) { HudFrame { rows = List.copyOf(rows); } }
    private static final class Hud {
        final Player player; final String objectiveName;
        final AtomicBoolean queued = new AtomicBoolean(), installQueued = new AtomicBoolean();
        final AtomicReference<HudFrame> pending = new AtomicReference<>();
        volatile boolean closed, installed; volatile Scoreboard board; Scoreboard previousBoard;
        Objective objective; Component title; List<String> rows = List.of(); final List<String> entries = new ArrayList<>();
        Hud(Player player) { this.player = player; objectiveName = "sw_" + player.getUniqueId().toString().substring(0, 8); }
    }
}
