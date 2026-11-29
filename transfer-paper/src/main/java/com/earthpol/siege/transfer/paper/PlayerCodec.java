package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.*;
import java.util.*;

/** Version-pinned Paper NBT item bytes; no Java object serialization and no arbitrary PDC replacement. */
final class PlayerCodec {
    static final String STANDARD = "paper:standard-v1";
    static final String CODEC = "paper-item-nbt-v1";
    private static final int MAX_ITEMS = 512 * 1024;
    private static final int SLOTS = 36 + 4 + 1 + 1;
    record Effect(String type, int duration, int amplifier, boolean ambient, boolean particles, boolean icon) {}
    record State(int level, float exp, int totalExp, double health, double maximumHealth, double absorption,
                 int food, float saturation, float exhaustion, int fire, int freeze, int air, int maximumAir,
                 int heldSlot, int expCooldown, int arrows, int arrowRemoval, int stingers,
                 String gameMode, float walkSpeed, float flySpeed, boolean allowFlight, boolean flying,
                 List<Effect> effects, Map<String,Integer> cooldowns) {}
    private final Set<String> expected;
    private final Map<String, PaperCustody.StateAdapter> adapters;
    PlayerCodec(Set<String> expected, Map<String, PaperCustody.StateAdapter> adapters) {
        this.expected = Set.copyOf(expected); this.adapters = adapters;
    }
    Custody.Payload capture(Player player) throws IOException {
        return capture(player,false);
    }
    Custody.Payload captureOffline(Player player) throws IOException {
        return capture(player,true);
    }
    private Custody.Payload capture(Player player, boolean offline) throws IOException {
        if(offline)PaperCheckpoint.main();else PaperCheckpoint.playerThread(player);
        ItemStack[] slots = slots(player);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(SLOTS);
            for (ItemStack item : slots) {
                byte[] bytes = item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes();
                if (bytes.length > MAX_ITEMS || buffer.size() + bytes.length + 4 > MAX_ITEMS)
                    throw new IOException("Player inventory exceeds the transfer byte limit");
                out.writeInt(bytes.length); out.write(bytes);
            }
        }
        Map<String,Integer> cooldowns = new TreeMap<>();
        for (Material type : Material.values()) if (type.isItem()) {
            int ticks = player.getCooldown(type);
            if (ticks > 0) cooldowns.put(type.getKey().toString(), ticks);
        }
        for (ItemStack item : slots) if (item != null && item.hasItemMeta() && item.getItemMeta().hasUseCooldown()) {
            NamespacedKey group = item.getItemMeta().getUseCooldown().getCooldownGroup();
            if (group != null && player.getCooldown(group) > 0) cooldowns.put(group.toString(), player.getCooldown(group));
        }
        List<Effect> effects = player.getActivePotionEffects().stream().map(e -> new Effect(e.getType().getKey().toString(),
                e.getDuration(), e.getAmplifier(), e.isAmbient(), e.hasParticles(), e.hasIcon())).toList();
        State state = new State(player.getLevel(), player.getExp(), player.getTotalExperience(), Math.max(1,player.getHealth()),
                player.getAttribute(Attribute.MAX_HEALTH).getValue(), player.getAbsorptionAmount(), player.getFoodLevel(),
                player.getSaturation(), player.getExhaustion(), player.getFireTicks(), player.getFreezeTicks(), player.getRemainingAir(),
                player.getMaximumAir(), player.getInventory().getHeldItemSlot(), player.getExpCooldown(), player.getArrowsInBody(),
                player.getNextArrowRemoval(), player.getBeeStingerCooldown(), player.getGameMode().name(), player.getWalkSpeed(),
                player.getFlySpeed(), player.getAllowFlight(), player.isFlying(), effects, cooldowns);
        Map<String,String> metadata = new TreeMap<>();
        metadata.put("adapters", String.join(",", new TreeSet<>(expected)));
        metadata.put(STANDARD, Protocol.JSON.toJson(state));
        for (var adapter : adapters.values()) metadata.put(adapter.id(), Objects.requireNonNull(
                offline ? adapter.captureOffline(player) : adapter.capture(player)));
        if (Protocol.JSON.toJson(metadata).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 64 * 1024)
            throw new IOException("Player metadata exceeds the transfer byte limit");
        return new Custody.Payload(CODEC, Bukkit.getMinecraftVersion(), Bukkit.getUnsafe().getDataVersion(),
                Base64.getEncoder().encodeToString(buffer.toByteArray()), metadata);
    }
    void apply(Player player, Custody.Payload payload) throws IOException {
        PaperCheckpoint.playerThread(player);
        validate(payload);
        ItemStack[] items = decode(payload);
        State state = Protocol.JSON.fromJson(payload.state().get(STANDARD), State.class);
        if (state == null || state.effects() == null || state.cooldowns() == null) throw new IOException("Missing standard player state");
        player.closeInventory();
        player.getInventory().setStorageContents(Arrays.copyOfRange(items, 0, 36));
        player.getInventory().setArmorContents(Arrays.copyOfRange(items, 36, 40));
        player.getInventory().setItemInOffHand(items[40]); player.setItemOnCursor(items[41]);
        player.getInventory().setHeldItemSlot(state.heldSlot());
        for (PotionEffect effect : player.getActivePotionEffects()) player.removePotionEffect(effect.getType());
        for (Effect effect : state.effects()) {
            PotionEffectType type = Registry.EFFECT.get(Objects.requireNonNull(NamespacedKey.fromString(effect.type())));
            if (type == null) throw new IOException("Unsupported transferred potion effect");
            player.addPotionEffect(new PotionEffect(type,effect.duration(),effect.amplifier(),effect.ambient(),effect.particles(),effect.icon()));
        }
        player.setTotalExperience(state.totalExp()); player.setLevel(state.level()); player.setExp(state.exp());
        player.setFoodLevel(state.food()); player.setSaturation(state.saturation()); player.setExhaustion(state.exhaustion());
        player.setFireTicks(state.fire()); player.setFreezeTicks(state.freeze()); player.setMaximumAir(state.maximumAir()); player.setRemainingAir(state.air());
        player.setExpCooldown(state.expCooldown()); player.setArrowsInBody(state.arrows()); player.setNextArrowRemoval(state.arrowRemoval());
        player.setBeeStingerCooldown(state.stingers()); player.setGameMode(GameMode.valueOf(state.gameMode()));
        player.setWalkSpeed(state.walkSpeed()); player.setFlySpeed(state.flySpeed()); player.setAllowFlight(state.allowFlight());
        player.setFlying(state.flying()); player.setFallDistance(0); player.setVelocity(new org.bukkit.util.Vector());
        for (Material type : Material.values()) if (type.isItem() && player.getCooldown(type) > 0) player.setCooldown(type,0);
        for (var cooldown : state.cooldowns().entrySet()) player.setCooldown(Objects.requireNonNull(NamespacedKey.fromString(cooldown.getKey())),cooldown.getValue());
        for (var adapter : adapters.values()) adapter.apply(player, payload.state().get(adapter.id()));
        double maximum = player.getAttribute(Attribute.MAX_HEALTH).getValue();
        if (Math.abs(maximum-state.maximumHealth()) > 0.00001 || state.health() > maximum)
            throw new IOException("Maximum health differs between backend adapters; inventory stays quarantined");
        player.setHealth(state.health()); player.setAbsorptionAmount(state.absorption());
    }
    void validate(Custody.Payload payload) throws IOException {
        if (payload == null || !CODEC.equals(payload.codec()) || !Bukkit.getMinecraftVersion().equals(payload.minecraftVersion())
                || Bukkit.getUnsafe().getDataVersion() != payload.dataVersion() || payload.state() == null
                || !String.join(",", new TreeSet<>(expected)).equals(payload.state().get("adapters")))
            throw new IOException("Inventory codec, Minecraft data version, or state adapters do not match");
    }
    /** Asset-free first-arrival proof; custom adapters require their own explicit recovery contract. */
    static boolean emptyCarried(Custody.Payload payload) {
        try {
            if(payload==null || !CODEC.equals(payload.codec()) || payload.state()==null
                    || !payload.state().keySet().equals(Set.of("adapters",STANDARD)) || !STANDARD.equals(payload.state().get("adapters")))return false;
            State state=Protocol.JSON.fromJson(payload.state().get(STANDARD),State.class);
            if(state==null || state.level()!=0 || state.totalExp()!=0 || Float.compare(state.exp(),0)!=0)return false;
            try(var input=new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(payload.itemsBase64())))) {
                if(input.readInt()!=SLOTS)return false;
                for(int slot=0;slot<SLOTS;slot++)if(input.readInt()!=0)return false;
                return input.available()==0;
            }
        }catch(IOException | RuntimeException error){return false;}
    }
    private static ItemStack[] decode(Custody.Payload payload) throws IOException {
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(payload.itemsBase64()); }
        catch (IllegalArgumentException exception) { throw new IOException("Invalid inventory byte encoding", exception); }
        if (bytes.length > MAX_ITEMS) throw new IOException("Inventory exceeds transfer byte limit");
        ItemStack[] result = new ItemStack[SLOTS];
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != SLOTS) throw new IOException("Unsupported inventory slot layout");
            for (int i=0;i<SLOTS;i++) {
                int length=input.readInt();
                if (length<0 || length>input.available()) throw new IOException("Invalid item byte length");
                if (length>0) result[i]=ItemStack.deserializeBytes(input.readNBytes(length));
            }
            if (input.available()!=0) throw new IOException("Unexpected inventory bytes");
        }
        return result;
    }
    static void clear(Player player) {
        player.closeInventory(); clearOffline(player);
    }
    static void clearOffline(Player player) {
        player.getInventory().clear(); player.getInventory().setArmorContents(new ItemStack[4]);
        player.getInventory().setItemInOffHand(null); player.setItemOnCursor(null);
        player.setTotalExperience(0); player.setLevel(0); player.setExp(0);
    }
    private static ItemStack[] slots(Player player) {
        ItemStack[] result=new ItemStack[SLOTS];
        System.arraycopy(player.getInventory().getStorageContents(),0,result,0,36);
        System.arraycopy(player.getInventory().getArmorContents(),0,result,36,4);
        result[40]=player.getInventory().getItemInOffHand(); result[41]=player.getItemOnCursor();
        return result;
    }
}
