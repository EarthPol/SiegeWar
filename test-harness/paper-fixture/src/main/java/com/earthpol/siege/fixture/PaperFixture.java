package com.earthpol.siege.fixture;

import com.google.gson.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.*;
import org.bukkit.block.Chest;
import org.bukkit.block.ShulkerBox;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Authenticated loopback test control; this artifact is deliberately outside the product reactor. */
public final class PaperFixture extends JavaPlugin implements Listener {
    private static final Gson JSON = new Gson();
    private static final Set<String> NAMES = Set.of("SiegeAlice", "SiegeBob", "SiegeDefender");
    private HttpServer server;
    private ExecutorService executor;
    private String token;
    private boolean regionThreads;
    private boolean canvasDevelopment;
    private final Set<UUID> grantedOperators = new HashSet<>();

    @Override public void onEnable() {
        try {
            Path settings=getDataFolder().toPath().resolve("control.json");
            JsonObject configured=null;
            if(Files.isRegularFile(settings,LinkOption.NOFOLLOW_LINKS)) {
                if(Files.size(settings)>16384)throw new IllegalStateException("Fixture settings exceed limit");
                configured=JSON.fromJson(Files.readString(settings),JsonObject.class);
            }
            String mode=configured==null?System.getenv("SIEGE_FIXTURE_MODE"):configured.get("mode").getAsString();
            canvasDevelopment="CANVAS_DEVELOPMENT_BOTS_ONLY".equals(mode);
            if(canvasDevelopment) {
                String version=Bukkit.getMinecraftVersion();
                String profile=switch(version) {
                    case "26.2" -> "canvas-26.2-941";
                    case "26.3" -> "canvas-26.3-1048";
                    default -> throw new IllegalStateException("Development bot fixture requires an exact pinned Canvas profile");
                };
                requireCanvasProfile(version, profile);
                Path secret=getDataFolder().toPath().resolve("control.token");
                if(!Files.isRegularFile(secret,LinkOption.NOFOLLOW_LINKS)||Files.size(secret)>1024)
                    throw new IllegalStateException("Private fixture token file missing");
                token=Files.readString(secret).strip();
            } else {
                if (!"LOCALHOST_DISPOSABLE_ONLY".equals(mode) || !getServer().getIp().equals("127.0.0.1"))
                    throw new IllegalStateException("Fixture requires explicit isolated test mode");
                if ("26.3".equals(System.getenv("SIEGE_TEST_MINECRAFT_VERSION")))
                    requireCanvasProfile("26.3", "canvas-26.3-1048");
                token = Objects.requireNonNull(System.getenv("SIEGE_FIXTURE_TOKEN"));
            }
            regionThreads = canvasDevelopment || Boolean.parseBoolean(System.getenv("SIEGE_FIXTURE_REGION_THREADS"));
            if (token.length() < 32) throw new IllegalStateException("Fixture token missing");
            int port = configured==null?Integer.parseInt(System.getenv("SIEGE_FIXTURE_PORT")):configured.get("port").getAsInt();
            if(port<1024||port>65535)throw new IllegalStateException("Invalid fixture HTTP port");
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 8);
            executor = Executors.newFixedThreadPool(2);
            server.setExecutor(executor);
            server.createContext("/", this::request);
            getServer().getPluginManager().registerEvents(this, this);
            server.start();
            getLogger().info("Bot fixture ready on loopback port " + port);
        } catch (Exception error) { throw new IllegalStateException("Local fixture initialization failed", error); }
    }

    private static void requireCanvasProfile(String version, String profile) throws ReflectiveOperationException {
        Class<?> monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,null);
        if(!version.equals(Bukkit.getMinecraftVersion()) || !profile.equals(monitor.getField("PROFILE").get(null))
                || !Boolean.TRUE.equals(monitor.getField("installed").get(null)))
            throw new IllegalStateException("Bot fixture requires pinned Canvas profile " + profile);
        monitor.getMethod("healthy").invoke(null);
    }

    @Override public void onDisable() { if(server != null)server.stop(0);if(executor != null)executor.shutdownNow();for(UUID id:grantedOperators)getServer().getOfflinePlayer(id).setOp(false); }

    @EventHandler public void join(PlayerJoinEvent event) {if(fixturePlayer(event.getPlayer())){Player player=event.getPlayer();if(!player.isOp()){grantedOperators.add(player.getUniqueId());player.setOp(true);}var permissions=player.addAttachment(this);for(String node:List.of("siegebridge.declare","siegebridge.declare.nation","siegebridge.participate","siegebridge.spectate","siegebridge.admin","siegewar.town.siege.battle.points","siegewar.nation.siege.battle.points"))permissions.setPermission(node,true);}}

    private boolean fixturePlayer(Player player) {
        return NAMES.contains(player.getName()) && (!canvasDevelopment || player.getUniqueId().equals(
                UUID.nameUUIDFromBytes(("OfflinePlayer:"+player.getName()).getBytes(StandardCharsets.UTF_8))));
    }

    private void request(HttpExchange exchange) {
        try {
            if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                    || !MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8),
                    Objects.toString(exchange.getRequestHeaders().getFirst("Authorization"), "").getBytes(StandardCharsets.UTF_8))) {
                reply(exchange, 403, Map.of("error", "denied"));return;
            }
            byte[] data = exchange.getRequestBody().readNBytes(65537);
            if (data.length > 65536) throw new IllegalArgumentException("Request too large");
            JsonObject input=data.length==0?new JsonObject():JSON.fromJson(new String(data,StandardCharsets.UTF_8),JsonObject.class);
            CompletableFuture<Object> result=new CompletableFuture<>();
            dispatch(exchange.getRequestURI().getPath(),input,result);
            reply(exchange,200,result.get(40,TimeUnit.SECONDS));
        } catch(Exception error) {
            try {Throwable cause=error.getCause()==null?error:error.getCause();reply(exchange,500,Map.of("error",cause.toString()));}catch(Exception ignored) { }
        } finally {exchange.close();}
    }

    private void dispatch(String path,JsonObject input,CompletableFuture<Object> result) {
        getServer().getGlobalRegionScheduler().execute(this,()->{
            try {
                if(path.equals("/status")||path.equals("/townState")||path.equals("/command")&&!input.has("player")) {
                    result.complete(act(path,input));return;
                }
                Player player=player(input);
                entity(player,result,()->{
                    Location target=null;
                    if(path.equals("/teleport")) {
                        World world=input.has("world")?getServer().getWorld(input.get("world").getAsString()):player.getWorld();
                        target=new Location(Objects.requireNonNull(world),input.get("x").getAsDouble(),input.get("y").getAsDouble(),input.get("z").getAsDouble());
                    } else if(regionThreads&&!canvasDevelopment&&Set.of("/chest","/chestState","/withdraw","/stash","/bed").contains(path)) {
                        // Move this controlled fixture actor to the block's region before touching either inventory.
                        target=new Location(player.getWorld(),path.equals("/bed")?8.5:4.5,66,path.equals("/bed")?8.5:4.5);
                    }
                    if(target==null)result.complete(act(path,input));
                    else player.teleportAsync(target).whenComplete((moved,error)->{
                        if(error!=null)result.completeExceptionally(error);
                        else if(!moved)result.completeExceptionally(new IllegalStateException("Fixture teleport was rejected"));
                        else entity(player,result,()->result.complete(path.equals("/teleport")?inspect(player):act(path,input)));
                    });
                });
            } catch(Throwable error) {result.completeExceptionally(error);}
        });
    }
    private void entity(Player player,CompletableFuture<Object> result,ThrowingAction action) {
        if(player.getScheduler().run(this,task->{try{action.run();}catch(Throwable error){result.completeExceptionally(error);}},
                ()->result.completeExceptionally(new IllegalStateException("Fixture player retired")))==null)
            result.completeExceptionally(new IllegalStateException("Fixture player scheduler retired"));
    }
    @FunctionalInterface private interface ThrowingAction {void run() throws Exception;}

    private Object act(String path,JsonObject request) throws Exception {
        if(path.equals("/status"))return Map.of("players",getServer().getOnlinePlayers().stream().map(Player::getName).toList(),"worlds",getServer().getWorlds().stream().map(World::getName).toList(),"worldDetails",getServer().getWorlds().stream().map(world->Map.of("name",world.getName(),"key",world.getKey().toString(),"directory",world.getWorldFolder().getAbsolutePath())).toList(),"plugins",Arrays.stream(getServer().getPluginManager().getPlugins()).map(p->p.getName()+":"+p.isEnabled()).toList(),"storage",storage(),"custody",custody(null));
        if(path.equals("/townState"))return townState(request.get("town").getAsString());
        if(path.equals("/command")) {
            String command=request.get("command").getAsString();
            boolean accepted=getServer().dispatchCommand(request.has("player")?player(request):getServer().getConsoleSender(),command);
            return Map.of("accepted",accepted);
        }
        Player player=player(request);
        return switch(path) {
            case "/inspect" -> inspect(player);
            case "/survival" -> {player.setGameMode(GameMode.SURVIVAL);if(canvasDevelopment)player.setAllowFlight(true);yield inspect(player);}
            case "/save" -> {player.saveData();yield inspect(player);}
            case "/enderCarry" -> {ItemStack source=player.getEnderChest().getItem(0);ItemStack target=player.getInventory().getItem(0);if(source==null||source.getType().isAir()||target!=null&&!target.getType().isAir())throw new IllegalStateException("Existing ender stack and empty carried destination required");player.getInventory().setItem(0,source.clone());player.getEnderChest().setItem(0,null);yield inspect(player);}
            case "/seed" -> {seed(player);yield inspect(player);}
            case "/kill" -> {player.setHealth(0);yield Map.of("deathTriggered",true);}
            case "/duel" -> {Player victim=Objects.requireNonNull(getServer().getPlayerExact(request.get("target").getAsString()));if(!fixturePlayer(victim)||!victim.getWorld().equals(player.getWorld())||victim.getLocation().distanceSquared(player.getLocation())>16||!Bukkit.isOwnedByCurrentRegion(victim))throw new IllegalStateException("Fixture bots must share a nearby entity region");victim.damage(100,player);yield Map.of("damageTriggered",true);}
            case "/pickup" -> {int enabled=0;for(var entity:player.getNearbyEntities(8,4,8))if(entity instanceof Item dropped&&dropped.getItemStack().hasItemMeta()&&dropped.getItemStack().getItemMeta().getPersistentDataContainer().has(new NamespacedKey(this,"fixture-id"))){dropped.setPickupDelay(0);enabled++;}yield Map.of("enabledDrops",enabled);}
            case "/respawn" -> {player.spigot().respawn();yield Map.of("respawnTriggered",true);}
            case "/teleport" -> {World world=request.has("world")?getServer().getWorld(request.get("world").getAsString()):player.getWorld();player.teleport(new Location(world,request.get("x").getAsDouble(),request.get("y").getAsDouble(),request.get("z").getAsDouble()));yield inspect(player);}
            case "/bed" -> {if(canvasDevelopment)throw new IllegalStateException("Native development worlds are not modified for fixture beds");Location bed=new Location(player.getWorld(),8,65,8);for(int x=6;x<11;x++)for(int z=5;z<11;z++)bed.getWorld().getBlockAt(x,64,z).setType(Material.STONE);org.bukkit.block.data.type.Bed foot=(org.bukkit.block.data.type.Bed)Material.RED_BED.createBlockData();foot.setFacing(org.bukkit.block.BlockFace.NORTH);foot.setPart(org.bukkit.block.data.type.Bed.Part.FOOT);bed.getBlock().setBlockData(foot,false);org.bukkit.block.data.type.Bed head=(org.bukkit.block.data.type.Bed)foot.clone();head.setPart(org.bukkit.block.data.type.Bed.Part.HEAD);bed.clone().add(0,0,-1).getBlock().setBlockData(head,false);player.setRespawnLocation(bed,true);yield inspect(player);}
            case "/chest" -> {Location chest=chest(player);chest.getBlock().setType(Material.CHEST);Chest state=(Chest)chest.getBlock().getState();state.getSnapshotInventory().setItem(0,tag(new ItemStack(Material.DIAMOND,13),player.getName()+"-withdrawal"));state.getSnapshotInventory().setItem(1,tag(new ItemStack(Material.EMERALD,23),"copied-storage-must-stay-main"));state.update(true,false);yield inspect(player);}
            case "/chestState" -> {Chest state=(Chest)chest(player).getBlock().getState();yield Arrays.stream(state.getBlockInventory().getContents()).map(this::item).toList();}
            case "/withdraw" -> {Chest state=(Chest)chest(player).getBlock().getState();ItemStack item=state.getSnapshotInventory().getItem(0);if(item==null)throw new IllegalStateException("Chest empty");if(!player.getInventory().addItem(item.clone()).isEmpty())throw new IllegalStateException("Inventory full");state.getSnapshotInventory().setItem(0,null);state.update(true,false);yield inspect(player);}
            case "/stash" -> {int slot=request.get("slot").getAsInt();ItemStack item=player.getInventory().getItem(slot);if(item==null||item.getType().isAir())throw new IllegalStateException("Source slot empty");int amount=request.has("amount")?request.get("amount").getAsInt():item.getAmount();if(amount<1||amount>item.getAmount())throw new IllegalArgumentException("Invalid stash amount");ItemStack stored=item.clone();stored.setAmount(amount);Location location=chest(player);location.getBlock().setType(Material.CHEST);Chest state=(Chest)location.getBlock().getState();if(!state.getSnapshotInventory().addItem(stored).isEmpty())throw new IllegalStateException("Chest full");state.update(true,false);ItemStack remaining=item.clone();remaining.setAmount(item.getAmount()-amount);player.getInventory().setItem(slot,remaining.getAmount()==0?null:remaining);yield inspect(player);}
            case "/drop" -> {int slot=request.get("slot").getAsInt();ItemStack item=player.getInventory().getItem(slot);if(item==null||item.getType().isAir())throw new IllegalStateException("Source slot empty");player.getWorld().dropItem(player.getLocation().clone().add(4,0,0),item.clone()).setPickupDelay(6000);player.getInventory().setItem(slot,null);yield inspect(player);}
            case "/drops" -> player.getNearbyEntities(16,8,16).stream().filter(Item.class::isInstance).map(Item.class::cast).map(i->Map.of("uuid",i.getUniqueId().toString(),"item",item(i.getItemStack()),"x",i.getLocation().getX(),"y",i.getLocation().getY(),"z",i.getLocation().getZ())).toList();
            default -> throw new IllegalArgumentException("Unknown fixture action");
        };
    }

    private Player player(JsonObject request) {Player player=getServer().getPlayerExact(request.get("player").getAsString());if(player==null||!fixturePlayer(player))throw new IllegalArgumentException("Fixed fixture player is not online");return player;}
    private Object townState(String name) throws Exception {
        var towny=Objects.requireNonNull(getServer().getPluginManager().getPlugin("Towny"));
        ClassLoader loader=towny.getClass().getClassLoader();
        Class<?> api=loader.loadClass("com.palmergames.bukkit.towny.TownyAPI");
        Object town=api.getMethod("getTown",String.class).invoke(api.getMethod("getInstance").invoke(null),name);
        if(town==null)throw new IllegalArgumentException("Town missing");
        Map<String,Object> values=new LinkedHashMap<>();values.put("town",name);
        for(String key:List.of("siegebridge_outcome","siegebridge_immunity_until","siegebridge_cancellation")){
            Class<?> type=loader.loadClass("com.palmergames.bukkit.towny.object.metadata."+(key.endsWith("_until")?"LongDataField":"StringDataField"));
            Object field=town.getClass().getMethod("getMetadata",String.class,Class.class).invoke(town,key,type);
            values.put(key,field==null?null:field.getClass().getMethod("getValue").invoke(field));
        }
        return values;
    }
    private Location chest(Player player){if(canvasDevelopment){if(!player.getWorld().getName().startsWith("siege_"))throw new IllegalStateException("Fixture chests are limited to the siege instance");return player.getLocation().clone().add(2,0,0).getBlock().getLocation();}return new Location(player.getWorld(),4,65,4);}

    private void seed(Player player) {
        player.getInventory().clear();player.getEnderChest().clear();player.setGameMode(GameMode.SURVIVAL);if(canvasDevelopment)player.setAllowFlight(true);
        ItemStack sword=tag(new ItemStack(Material.DIAMOND_SWORD),player.getName()+"-sword");
        sword.addUnsafeEnchantment(Enchantment.SHARPNESS,3);Damageable swordMeta=(Damageable)sword.getItemMeta();swordMeta.setDamage(17);sword.setItemMeta(swordMeta);player.getInventory().setItem(0,sword);
        ItemStack box=tag(new ItemStack(Material.PURPLE_SHULKER_BOX),player.getName()+"-supplies");
        BlockStateMeta boxMeta=(BlockStateMeta)box.getItemMeta();ShulkerBox shulker=(ShulkerBox)boxMeta.getBlockState();
        shulker.getInventory().setItem(0,tag(new ItemStack(Material.GOLDEN_CARROT,19),player.getName()+"-nested-food"));shulker.getInventory().setItem(8,tag(new ItemStack(Material.POTION,2),player.getName()+"-nested-potions"));boxMeta.setBlockState(shulker);box.setItemMeta(boxMeta);player.getInventory().setItem(1,box);
        player.getInventory().setItem(2,tag(new ItemStack(Material.ENDER_PEARL,5),player.getName()+"-pearls"));
        player.getInventory().setHelmet(tag(new ItemStack(Material.DIAMOND_HELMET),player.getName()+"-helmet"));player.getInventory().setItemInOffHand(tag(new ItemStack(Material.SHIELD),player.getName()+"-offhand"));
        player.getEnderChest().setItem(0,tag(new ItemStack(Material.NETHERITE_INGOT,7),player.getName()+"-ender-main-only"));
        player.setLevel(17);player.setExp(.375f);player.setTotalExperience(500);player.setFoodLevel(18);player.setSaturation(5.5f);player.setHealth(18);
        player.saveData();
    }

    private ItemStack tag(ItemStack item,String id){ItemMeta meta=item.getItemMeta();meta.displayName(net.kyori.adventure.text.Component.text(id));meta.getPersistentDataContainer().set(new NamespacedKey(this,"fixture-id"),PersistentDataType.STRING,id);item.setItemMeta(meta);return item;}
    private Map<String,Object> item(ItemStack item) {if(item==null||item.getType().isAir())return Map.of("type","AIR");Map<String,Object> out=new LinkedHashMap<>();out.put("type",item.getType().name());out.put("amount",item.getAmount());out.put("id",Objects.toString(item.getItemMeta().getPersistentDataContainer().get(new NamespacedKey(this,"fixture-id"),PersistentDataType.STRING),""));out.put("damage",item.getItemMeta() instanceof Damageable damage?damage.getDamage():0);Map<String,Integer> enchantments=new TreeMap<>();item.getEnchantments().forEach((enchantment,level)->enchantments.put(enchantment.getKey().toString(),level));out.put("enchantments",enchantments);out.put("bytes",Base64.getEncoder().encodeToString(item.serializeAsBytes()));out.put("normalizedBytes",Base64.getEncoder().encodeToString(normalized(item).serializeAsBytes()));if(item.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box)out.put("contents",Arrays.stream(box.getInventory().getContents()).map(this::item).toList());return out;}
    private ItemStack normalized(ItemStack source){if(source==null||source.getType().isAir())return source;ItemStack copy=source.clone();ItemMeta meta=copy.getItemMeta();meta.getPersistentDataContainer().remove(Objects.requireNonNull(NamespacedKey.fromString("siegeruntime:sandbox_item")));meta.getPersistentDataContainer().remove(Objects.requireNonNull(NamespacedKey.fromString("siegeruntime:custody_death_drop")));if(meta instanceof BlockStateMeta blockMeta&&blockMeta.getBlockState() instanceof org.bukkit.block.Container container){var inventory=container.getSnapshotInventory();for(int slot=0;slot<inventory.getSize();slot++)inventory.setItem(slot,normalized(inventory.getItem(slot)));blockMeta.setBlockState(container);}if(meta instanceof org.bukkit.inventory.meta.BundleMeta bundle)bundle.setItems(bundle.getItems().stream().map(this::normalized).toList());copy.setItemMeta(meta);return copy;}
    private Object inspect(Player player) {Map<String,Object> out=new LinkedHashMap<>();Location location=player.getLocation();out.put("player",player.getName());out.put("uuid",player.getUniqueId().toString());out.put("world",location.getWorld().getName());out.put("x",location.getX());out.put("y",location.getY());out.put("z",location.getZ());out.put("dead",player.isDead());out.put("inventory",Arrays.stream(player.getInventory().getContents()).map(this::item).toList());out.put("cursor",item(player.getItemOnCursor()));out.put("ender",Arrays.stream(player.getEnderChest().getContents()).map(this::item).toList());out.put("level",player.getLevel());out.put("exp",player.getExp());out.put("totalExperience",player.getTotalExperience());out.put("health",player.getHealth());out.put("food",player.getFoodLevel());out.put("bed",player.getRespawnLocation()==null?"":player.getRespawnLocation().toString());out.put("custody",custody(player));return out;}
    @SuppressWarnings({"rawtypes","unchecked"}) private Object custody(Player player) {try{for(Class service:getServer().getServicesManager().getKnownServices())if(service.getName().equals("com.earthpol.siege.transfer.paper.PaperCustody")){Object instance=getServer().getServicesManager().getRegistration(service).getProvider();if(player==null)return Map.of("quarantined",service.getMethod("quarantined").invoke(instance));return Map.of("active",service.getMethod("active",Player.class).invoke(instance,player),"frozen",service.getMethod("frozen",Player.class).invoke(instance,player),"quarantined",service.getMethod("quarantined").invoke(instance));}return Map.of("unavailable",true);}catch(Exception error){return Map.of("error",error.toString());}}
    private Object storage(){try{Class<?> monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,null);monitor.getMethod("healthy").invoke(null);return Map.of("healthy",true,"profile",monitor.getField("PROFILE").get(null),"generation",monitor.getMethod("generation").invoke(null),"instrumented",monitor.getField("transformed").get(null));}catch(Exception error){return Map.of("healthy",false,"error",error.getCause()==null?error.toString():error.getCause().toString());}}
    private void reply(HttpExchange exchange,int status,Object value) throws Exception {byte[] data=JSON.toJson(value).getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,data.length);exchange.getResponseBody().write(data);}
}
