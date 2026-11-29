package com.earthpol.siege.storage;

import com.earthpol.siege.transfer.paper.DurabilityAdapter;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;

/** Native loading for the independently pinned profiles, without login, entity insertion, or old-save fallback. */
final class PaperOfflinePlayer implements DurabilityAdapter.OfflinePlayer {
    private final UUID id;
    private final OfflinePlayerFile file;
    private final Player player;
    private final Object handle;
    private final ClassLoader loader;
    private final Runnable released;
    private final List<Runnable> removeModifiers=new ArrayList<>();
    private boolean closed;

    PaperOfflinePlayer(UUID id,Path directory,Runnable released)throws IOException {
        main();this.id=id;this.released=released;absent();file=new OfflinePlayerFile(directory,id);
        loader=Bukkit.getServer().getClass().getClassLoader();
        try {
            Class<?> tagType=type("net.minecraft.nbt.CompoundTag"),accounter=type("net.minecraft.nbt.NbtAccounter");
            Object tag=type("net.minecraft.nbt.NbtIo").getMethod("readCompressed",Path.class,accounter)
                    .invoke(null,file.path(),accounter.getMethod("create",long.class).invoke(null,32L*1024*1024));
            if((int)tagType.getMethod("getIntOr",String.class,int.class).invoke(tag,"DataVersion",-1)!=Bukkit.getUnsafe().getDataVersion())
                throw new IOException("Offline player data does not match the exact native data version");
            Optional<?> uuid=(Optional<?>)tagType.getMethod("getIntArray",String.class).invoke(tag,"UUID");
            if(uuid.isEmpty() || !(uuid.get() instanceof int[] parts) || parts.length!=4
                    || !id.equals(new UUID(((long)parts[0]<<32)|(parts[1]&0xffffffffL),((long)parts[2]<<32)|(parts[3]&0xffffffffL))))
                throw new IOException("Offline player data UUID does not match its filename");
            long most=requiredLong(tag,tagType,"WorldUUIDMost"),least=requiredLong(tag,tagType,"WorldUUIDLeast");
            World world=Bukkit.getWorld(new UUID(most,least));
            if(world==null)throw new IOException("The saved offline player's world is not loaded");
            Object server=Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            Object level=world.getClass().getMethod("getHandle").invoke(world);
            Optional<?> bukkit=(Optional<?>)tagType.getMethod("getCompound",String.class).invoke(tag,"bukkit");
            String name=bukkit.isEmpty()?"":(String)tagType.getMethod("getStringOr",String.class,String.class).invoke(bukkit.get(),"lastKnownName","");
            if(name.isBlank() || name.length()>16)throw new IOException("Offline player save has no valid last known profile name");
            Object profile=type("com.mojang.authlib.GameProfile").getConstructor(UUID.class,String.class)
                    .newInstance(id,name);
            handle=type("net.minecraft.server.level.ServerPlayer").getConstructor(type("net.minecraft.server.MinecraftServer"),
                    type("net.minecraft.server.level.ServerLevel"),type("com.mojang.authlib.GameProfile"),type("net.minecraft.server.level.ClientInformation"))
                    .newInstance(server,level,profile,type("net.minecraft.server.level.ClientInformation").getMethod("createDefault").invoke(null));
            // Native load can force the server's default mode; detached reconstruction restores the saved state afterward.
            Class<?> gameType=type("net.minecraft.world.level.GameType");Object mode=handle.getClass().getField("gameMode").get(handle);
            int current=(int)tagType.getMethod("getIntOr",String.class,int.class).invoke(tag,"playerGameType",-1);
            int previous=(int)tagType.getMethod("getIntOr",String.class,int.class).invoke(tag,"previousPlayerGameType",-1);
            if(current<0 || current>3 || previous < -1 || previous>3)throw new IOException("Offline player game mode is missing or invalid");
            Method setMode=type("net.minecraft.server.level.ServerPlayerGameMode").getDeclaredMethod("setGameModeForPlayer",gameType,gameType);
            setMode.setAccessible(true);
            Class<?> reporterType=type("net.minecraft.util.ProblemReporter");Object reporter=type("net.minecraft.util.ProblemReporter$Collector").getConstructor().newInstance();
            Object input=type("net.minecraft.world.level.storage.TagValueInput").getMethod("create",reporterType,
                    type("net.minecraft.core.HolderLookup$Provider"),tagType).invoke(null,reporter,handle.getClass().getMethod("registryAccess").invoke(handle),tag);
            handle.getClass().getMethod("load",type("net.minecraft.world.level.storage.ValueInput")).invoke(handle,input);
            // This protected native setter changes only the detached mode fields and abilities; it emits no events.
            setMode.invoke(mode,gameType.getMethod("byId",int.class).invoke(null,current),
                    previous==-1?null:gameType.getMethod("byId",int.class).invoke(null,previous));
            // Setting the mode adjusts ability flags, so reapply the exact saved flags and both native speeds last.
            Class<?> packed=type("net.minecraft.world.entity.player.Abilities$Packed");
            Optional<?> abilities=(Optional<?>)type("net.minecraft.world.level.storage.ValueInput")
                    .getMethod("read",String.class,type("com.mojang.serialization.Codec"))
                    .invoke(input,"abilities",packed.getField("CODEC").get(null));
            if(abilities.isEmpty())throw new IOException("Offline player save has no exact native abilities");
            Object nativeAbilities=handle.getClass().getMethod("getAbilities").invoke(handle);
            nativeAbilities.getClass().getMethod("apply",packed).invoke(nativeAbilities,abilities.get());
            if(!(boolean)reporter.getClass().getMethod("isEmpty").invoke(reporter))throw new IOException("Offline player data contains native decoding problems");
            player=(Player)handle.getClass().getMethod("getBukkitEntity").invoke(handle);
            if(!id.equals(player.getUniqueId()) || !world.equals(player.getWorld()) || player.isOnline())throw new IOException("Detached player identity or world changed during native loading");
            refresh();
            // Native loading clamps health before equipment modifiers are reconstructed; restore its actual saved value.
            Optional<?> health=(Optional<?>)tagType.getMethod("getFloat",String.class).invoke(tag,"Health");
            if(health.isPresent()) {
                float saved=(float)health.get();double maximum=player.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue();
                if(!Float.isFinite(saved) || saved<0 || saved>maximum)throw new IOException("Saved offline health does not match reconstructed attributes");
                handle.getClass().getMethod("setHealth",float.class).invoke(handle,saved);
            }
            file.unchanged();absent();
        }catch(ReflectiveOperationException|RuntimeException error){throw failure("Pinned offline player loader failed",error);}
    }
    private static long requiredLong(Object tag,Class<?> type,String key)throws ReflectiveOperationException,IOException {
        Optional<?> value=(Optional<?>)type.getMethod("getLong",String.class).invoke(tag,key);
        if(value.isEmpty())throw new IOException("Offline player data has no saved world identity");return (long)value.get();
    }
    private Class<?> type(String name)throws ClassNotFoundException{return Class.forName(name,true,loader);}
    private static void main()throws IOException{if(!com.earthpol.siege.transfer.paper.BackendScheduler.globalThread())throw new IOException("Offline custody requires the global region scheduler");}
    private void absent()throws IOException{if(Bukkit.getPlayer(id)!=null)throw new IOException("Offline player joined during custody preparation");}
    void verify()throws IOException{main();if(closed)throw new IOException("Offline custody lease is closed");absent();file.unchanged();}
    void published()throws IOException{absent();file.published();}
    Path path(){return file.path();}
    @Override public Player player(){if(closed)throw new IllegalStateException("Offline custody lease is closed");return player;}
    @Override public void refresh()throws IOException {
        main();if(closed)throw new IOException("Offline custody lease is closed");absent();
        try {
            for(Runnable remove:removeModifiers)remove.run();removeModifiers.clear();
            Class<?> slotType=type("net.minecraft.world.entity.EquipmentSlot"),holder=type("net.minecraft.core.Holder");
            Class<?> modifier=type("net.minecraft.world.entity.ai.attributes.AttributeModifier");
            Method getItem=handle.getClass().getMethod("getItemBySlot",slotType),getAttribute=handle.getClass().getMethod("getAttribute",holder);
            for(Object slot:slotType.getEnumConstants()) {
                Object item=getItem.invoke(handle,slot);
                if((boolean)item.getClass().getMethod("isEmpty").invoke(item) || (boolean)item.getClass().getMethod("isBroken").invoke(item))continue;
                BiConsumer<Object,Object> apply=(attribute,value)-> {
                    try {
                        Object instance=getAttribute.invoke(handle,attribute);if(instance==null)return;
                        Object key=modifier.getMethod("id").invoke(value);
                        Method remove=instance.getClass().getMethod("removeModifier",modifier.getMethod("id").getReturnType());
                        remove.invoke(instance,key);instance.getClass().getMethod("addTransientModifier",modifier).invoke(instance,value);
                        removeModifiers.add(()->{try{remove.invoke(instance,key);}catch(ReflectiveOperationException error){throw new IllegalStateException(error);}});
                    }catch(ReflectiveOperationException error){throw new IllegalStateException(error);}
                };
                item.getClass().getMethod("forEachModifier",slotType,BiConsumer.class).invoke(item,slot,apply);
            }
            double maximum=player.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue();
            if(player.getHealth()>maximum)handle.getClass().getMethod("setHealth",float.class).invoke(handle,(float)maximum);
        }catch(ReflectiveOperationException|RuntimeException error){throw failure("Offline equipment reconstruction failed",error);}
    }
    @Override public void close()throws IOException{main();if(!closed){closed=true;released.run();}}
    private static IOException failure(String message,Throwable error) {
        Throwable cause=error instanceof InvocationTargetException invocation&&invocation.getCause()!=null?invocation.getCause():error;
        return new IOException(message,cause);
    }
}
