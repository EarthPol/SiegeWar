package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import com.earthpol.siege.towny.TownyContext.Projection;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Called by the ordered instance writer. Publish only after the context and battle pin are durable. */
final class TownyContextStore implements AutoCloseable {
    record Saved(Projection latest,UUID battleId,Projection battle) { }
    private record Published(Saved saved,TownyView latest,TownyView battle) { }
    private final AtomicJsonStore<Saved> store;
    private final Map<UUID,Published> views=new ConcurrentHashMap<>();
    TownyContextStore(Path directory)throws IOException {
        store=new AtomicJsonStore<>(directory,Saved.class);
        try{for(var entry:store.loadAll().entrySet()) {
            Saved value=entry.getValue();if(value.latest()==null||!entry.getKey().equals(value.latest().siegeId())
                    ||(value.battleId()==null)!=(value.battle()==null)||value.battle()!=null&&!entry.getKey().equals(value.battle().siegeId()))throw new IOException("Towny context identity or battle pin is incomplete");
            publish(entry.getKey(),value);
        }}catch(IOException|RuntimeException error){store.close();throw error;}
    }
    void apply(Projection context,UUID battleId)throws IOException {
        Objects.requireNonNull(context);Published previous=views.get(context.siegeId());
        if(previous!=null) {
            Projection prior=previous.saved().latest();
            if(context.revision()<prior.revision()||context.revision()==prior.revision()&&!context.equals(prior))throw new IOException("Towny context revision conflict");
            if(!prior.sameProtection(context))throw new IOException("Declaration-time claim protections cannot change");
            if(battleId!=null&&battleId.equals(previous.saved().battleId())&&!context.equals(previous.saved().battle()))throw new IOException("An authorized battle cannot replace its pinned Towny facts");
        }
        Saved saved=new Saved(context,battleId==null&&previous!=null?previous.saved().battleId():battleId,
                battleId==null?(previous==null?null:previous.saved().battle()):context);
        if(previous!=null&&saved.equals(previous.saved()))return;
        TownyView latest=new TownyView(context),battle=saved.battle()==null?null:new TownyView(saved.battle());
        store.save(context.siegeId(),saved);views.put(context.siegeId(),new Published(saved,latest,battle));
    }
    private void publish(UUID id,Saved saved){views.put(id,new Published(saved,new TownyView(saved.latest()),saved.battle()==null?null:new TownyView(saved.battle())));}
    TownyView view(UUID siege,UUID activeBattle){Published value=views.get(siege);return value==null?null:activeBattle==null?value.latest():activeBattle.equals(value.saved().battleId())?value.battle():null;}
    @Override public void close()throws IOException{store.close();}
}
