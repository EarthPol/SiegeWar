package com.gmail.goosius.siegewar.events;

import com.gmail.goosius.siegewar.SiegeController;
import com.gmail.goosius.siegewar.enums.SiegeSide;
import com.gmail.goosius.siegewar.enums.SiegeStatus;
import com.gmail.goosius.siegewar.objects.Siege;
import com.palmergames.bukkit.towny.exceptions.TownyException;
import com.palmergames.bukkit.towny.object.Translatable;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** A validated end request for a siege controlled by an instance provider. */
public final class RemoteSiegeEndRequestEvent extends Event {
    public enum Action { ATTACKER_ABANDON, DEFENDER_SURRENDER, CUSTOM }

    private static final HandlerList HANDLERS = new HandlerList();
    private final Siege siege;
    private final Player player;
    private final Action action;
    private final SiegeSide winner;
    private final NamespacedKey victoryId;
    private final Translatable victoryName;
    private final SiegeInstanceTakeoverEvent.Claim claim = new SiegeInstanceTakeoverEvent.Claim();

    private RemoteSiegeEndRequestEvent(Siege siege, @Nullable Player player, Action action, SiegeSide winner,
                                       @Nullable NamespacedKey victoryId, @Nullable Translatable victoryName) {
        super(!Bukkit.getServer().isPrimaryThread());
        this.siege = Objects.requireNonNull(siege);
        this.player = player;
        this.action = Objects.requireNonNull(action);
        this.winner = Objects.requireNonNull(winner);
        this.victoryId = victoryId;
        this.victoryName = victoryName;
    }

    public static void requestBanner(Siege siege, Player player, Action action) throws TownyException {
        SiegeSide winner = switch (action) {
            case ATTACKER_ABANDON -> SiegeSide.DEFENDERS;
            case DEFENDER_SURRENDER -> SiegeSide.ATTACKERS;
            case CUSTOM -> throw new IllegalArgumentException("A banner requires a surrender or abandonment action");
        };
        new RemoteSiegeEndRequestEvent(siege, Objects.requireNonNull(player), action, winner, null, null).dispatch();
    }

    public static void requestCustom(Siege siege, SiegeSide winner,
                                     @Nullable NamespacedKey id, @Nullable Translatable name) throws TownyException {
        new RemoteSiegeEndRequestEvent(siege, null, Action.CUSTOM, winner, id, name).dispatch();
    }

    private void dispatch() throws TownyException {
        if (SiegeController.getSiege(siege.getTown()) != siege || !siege.isRemoteControlled()
                || siege.getStatus() != SiegeStatus.IN_PROGRESS || !siege.isSiegeTypeAvailable())
            throw new TownyException(Translatable.of("msg_err_town_cannot_end_siege_as_finished"));
        Bukkit.getPluginManager().callEvent(this);
        if (!claim.isHandled())
            throw new TownyException(Translatable.literal("The siege instance controller is unavailable. Please try again later."));
    }

    public Siege getSiege() { return siege; }
    public @Nullable Player getPlayer() { return player; }
    public Action getAction() { return action; }
    public SiegeSide getWinner() { return winner; }
    public @Nullable NamespacedKey getVictoryId() { return victoryId; }
    public @Nullable Translatable getVictoryName() { return victoryName; }
    public SiegeInstanceTakeoverEvent.Claim claim() { return claim; }
    public boolean isHandled() { return claim.isHandled(); }
    @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
