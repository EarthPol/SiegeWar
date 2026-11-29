package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.google.gson.JsonObject;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ForcedSourceModeTest {
    private final UUID player=UUID.randomUUID(),transfer=UUID.randomUUID(),siege=UUID.randomUUID();
    private final PlayerCodec.State saved=new PlayerCodec.State(0,0,0,20,20,0,20,5,2.066f,-20,0,300,300,0,0,0,0,0,
            "SURVIVAL",.2f,1.0f,false,false,List.of(),Map.of());
    private Custody.Payload image(JsonObject state,String items,Map<String,String> extra) {
        Map<String,String> metadata=new HashMap<>(extra);metadata.put("adapters",PlayerCodec.STANDARD);metadata.put(PlayerCodec.STANDARD,Protocol.JSON.toJson(state));
        return new Custody.Payload(PlayerCodec.CODEC,"26.2",4903,Base64.getEncoder().encodeToString(items.getBytes()),metadata);
    }
    private JsonObject original(){return Protocol.JSON.toJsonTree(saved).getAsJsonObject();}
    private JsonObject forced(){var state=original();state.addProperty("gameMode","SPECTATOR");state.addProperty("allowFlight",true);state.addProperty("flying",true);return state;}
    private Custody.Payload originalImage(){return image(original(),"unchanged-items",Map.of());}
    private CustodyJournal.Entry entry(CustodyJournal.Stage stage,Map<DurabilityAdapter.Boundary,String> proofs,Custody.Payload after) {
        var image=originalImage();return new CustodyJournal.Entry(player,transfer,stage,image,image,Protocol.fingerprint(image),"journal-receipt",null,proofs,after);
    }
    private Custody.View view(Custody.Phase phase,long epoch){return new Custody.View(player,Custody.Backend.towny(),epoch,
            new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,null,Custody.Backend.towny(),new Custody.Backend(Custody.Kind.WORKER,"worker",siege,1),2,4,phase,null,Map.of(),1,null));}

    @Test void permitsOnlyThePositivelyProvenRequestedNeverDrainedSourceRetry() {
        var proof=Map.of(DurabilityAdapter.Boundary.SOURCE_BEFORE,"verified-original-image");var entry=entry(CustodyJournal.Stage.EXPORT_READY,proof,originalImage());
        assertTrue(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry,view(Custody.Phase.REQUESTED,2)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.WORKER,entry,view(Custody.Phase.REQUESTED,2)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry,view(Custody.Phase.REQUESTED,3)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry,view(Custody.Phase.RECONCILIATION_REQUIRED,2)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry(CustodyJournal.Stage.EXPORTED,proof,originalImage()),view(Custody.Phase.REQUESTED,2)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry(CustodyJournal.Stage.EXPORT_READY,Map.of(),originalImage()),view(Custody.Phase.REQUESTED,2)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry(CustodyJournal.Stage.EXPORT_READY,
                Map.of(DurabilityAdapter.Boundary.SOURCE_BEFORE,"before",DurabilityAdapter.Boundary.SOURCE_DRAINED,"drained"),originalImage()),view(Custody.Phase.REQUESTED,2)));
        assertFalse(ForcedSourceMode.eligible(Custody.Kind.TOWNY,entry(CustodyJournal.Stage.EXPORT_READY,proof,image(forced(),"unchanged-items",Map.of())),view(Custody.Phase.REQUESTED,2)));
    }

    @Test void restoresOnlyTheSavedModeAndFlagsWhileKeepingBothSpeedsAndAllAssetsExact()throws Exception {
        var result=ForcedSourceMode.stateToRestore(originalImage(),image(forced(),"unchanged-items",Map.of()),true);assertEquals(saved,result);
        List<String> calls=new ArrayList<>();Player subject=(Player)Proxy.newProxyInstance(Player.class.getClassLoader(),new Class<?>[]{Player.class},(proxy,method,args)->{
            switch(method.getName()) {
                case "setGameMode"->assertEquals(GameMode.SURVIVAL,args[0]);
                case "setAllowFlight","setFlying"->assertEquals(false,args[0]);
                default->throw new AssertionError("Unexpected asset/state mutation: "+method.getName());
            }
            calls.add(method.getName());return null;
        });
        ForcedSourceMode.restoreMode(subject,result);assertEquals(List.of("setGameMode","setAllowFlight","setFlying"),calls);
    }

    @Test void deniesDisabledForceDifferentAssetsAdaptersAndEveryOtherStandardField() {
        var expected=originalImage();
        assertThrows(IOException.class,()->ForcedSourceMode.stateToRestore(expected,image(forced(),"unchanged-items",Map.of()),false));
        assertThrows(IOException.class,()->ForcedSourceMode.stateToRestore(expected,image(forced(),"different-items",Map.of()),true));
        assertThrows(IOException.class,()->ForcedSourceMode.stateToRestore(image(original(),"unchanged-items",Map.of("custom:state","original")),
                image(forced(),"unchanged-items",Map.of("custom:state","changed")),true));
        for(String field:original().keySet())if(!Set.of("gameMode","allowFlight","flying").contains(field)) {
            var changed=forced();changed.addProperty(field,"different");
            assertThrows(IOException.class,()->ForcedSourceMode.stateToRestore(expected,image(changed,"unchanged-items",Map.of()),true),field);
        }
        var incomplete=forced();incomplete.remove("health");assertThrows(IOException.class,()->ForcedSourceMode.stateToRestore(expected,image(incomplete,"unchanged-items",Map.of()),true));
        var wrongFlags=forced();wrongFlags.addProperty("flying",false);assertThrows(IOException.class,()->ForcedSourceMode.stateToRestore(expected,image(wrongFlags,"unchanged-items",Map.of()),true));
    }
}
