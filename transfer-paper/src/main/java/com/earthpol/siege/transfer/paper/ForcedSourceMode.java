package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.logging.Logger;

/** Reconciles only the native login's forced mode over an already proven, never-drained source image. */
final class ForcedSourceMode {
    private ForcedSourceMode() { }

    static void restoreIfNeeded(Player player,PaperCustody.Settings settings,CustodyJournal.Entry entry,
                                Custody.View view,PlayerCodec codec,Logger logger)throws IOException {
        if(!eligible(settings.kind(),entry,view))return;
        PaperCheckpoint.playerThread(player);
        Custody.Payload expected=entry.payload(),current=codec.capture(player);
        if(Protocol.fingerprint(expected).equals(Protocol.fingerprint(current)))return;
        PlayerCodec.State state=stateToRestore(expected,current,nativeForcedSpectator());
        // Deliberately do not call PlayerCodec.apply: carried items, experience and every other field stay untouched.
        restoreMode(player,state);
        if(!Protocol.fingerprint(codec.capture(player)).equals(entry.fingerprint()))
            throw new IOException("Forced source mode restoration did not recover the exact original journal image");
        logger.info("[custody] restored-native-forced-mode player="+view.playerId()+" transfer="+entry.transferId()
                +" mode="+state.gameMode()+" originalImageVerified=true");
    }

    static boolean eligible(Custody.Kind kind,CustodyJournal.Entry entry,Custody.View view) {
        if(kind!=Custody.Kind.TOWNY||entry==null||view==null||entry.stage()!=CustodyJournal.Stage.EXPORT_READY)return false;
        var transfer=view.transfer();
        return transfer!=null&&transfer.phase()==Custody.Phase.REQUESTED&&transfer.reason()==Custody.Reason.ENTRY
                &&transfer.deathId()==null&&entry.deathId()==null&&Custody.Backend.towny().equals(transfer.source())
                &&transfer.source().equals(view.owner())&&transfer.destination().kind()==Custody.Kind.WORKER
                &&view.ownershipEpoch()==transfer.sourceEpoch()&&entry.playerId().equals(view.playerId())
                &&entry.playerId().equals(transfer.playerId())&&entry.transferId().equals(transfer.transferId())
                &&entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_BEFORE)
                &&!entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                &&entry.payload()!=null&&entry.after()!=null&&Objects.equals(entry.fingerprint(),Protocol.fingerprint(entry.payload()))
                &&Objects.equals(entry.fingerprint(),Protocol.fingerprint(entry.after()))
                &&(transfer.payload()==null||Objects.equals(entry.fingerprint(),Protocol.fingerprint(transfer.payload())));
    }

    static PlayerCodec.State stateToRestore(Custody.Payload expected,Custody.Payload current,boolean forcedSpectator)throws IOException {
        try {
            if(!forcedSpectator||expected==null||current==null||!PlayerCodec.CODEC.equals(expected.codec())
                    ||!expected.codec().equals(current.codec())||!expected.minecraftVersion().equals(current.minecraftVersion())
                    ||expected.dataVersion()!=current.dataVersion()||!expected.itemsBase64().equals(current.itemsBase64())
                    ||!expected.state().keySet().equals(current.state().keySet()))throw new IOException("Forced mode reconciliation lacks identical carried assets and native configuration");
            for(String key:expected.state().keySet())if(!key.equals(PlayerCodec.STANDARD)&&!Objects.equals(expected.state().get(key),current.state().get(key)))
                throw new IOException("Forced mode reconciliation found a changed state adapter");
            JsonObject before=Protocol.JSON.fromJson(expected.state().get(PlayerCodec.STANDARD),JsonObject.class);
            JsonObject after=Protocol.JSON.fromJson(current.state().get(PlayerCodec.STANDARD),JsonObject.class);
            Set<String> fields=new HashSet<>();for(var field:PlayerCodec.State.class.getRecordComponents())fields.add(field.getName());
            if(before==null||after==null||!before.keySet().equals(fields)||!after.keySet().equals(fields))
                throw new IOException("Forced mode reconciliation requires a complete exact standard state");
            PlayerCodec.State desired=Protocol.JSON.fromJson(before,PlayerCodec.State.class),actual=Protocol.JSON.fromJson(after,PlayerCodec.State.class);
            if(GameMode.valueOf(desired.gameMode())==GameMode.SPECTATOR||!"SPECTATOR".equals(actual.gameMode())||!actual.allowFlight()||!actual.flying())
                throw new IOException("Current player abilities do not match the native forced spectator mode");
            for(String key:List.of("gameMode","allowFlight","flying")){before.remove(key);after.remove(key);}
            if(!before.equals(after))throw new IOException("Forced mode reconciliation found changed experience or other saved state");
            return desired;
        }catch(RuntimeException error){throw new IOException("Forced mode reconciliation could not read the exact saved mode",error);}
    }

    static void restoreMode(Player player,PlayerCodec.State desired) {
        player.setGameMode(GameMode.valueOf(desired.gameMode()));
        player.setAllowFlight(desired.allowFlight());player.setFlying(desired.flying());
    }

    private static boolean nativeForcedSpectator()throws IOException {
        try {
            Object server=Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            // DedicatedServer returns null unless the effective native forceGameMode() flag is true.
            Object forced=server.getClass().getMethod("getForcedGameType").invoke(server);
            return forced!=null&&"spectator".equals(forced.getClass().getMethod("getName").invoke(forced));
        }catch(ReflectiveOperationException error){
            Throwable cause=error instanceof InvocationTargetException invocation&&invocation.getCause()!=null?invocation.getCause():error;
            throw new IOException("Effective native force-gamemode configuration could not be verified",cause);
        }
    }
}
