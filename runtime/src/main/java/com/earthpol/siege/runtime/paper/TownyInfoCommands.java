package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import com.earthpol.siege.transfer.paper.TownyScreens;
import com.earthpol.siege.towny.TownyContext.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Read-only Towny commands backed exclusively by the instance's committed political view. */
final class TownyInfoCommands implements TabExecutor,Listener {
    private final JavaPlugin plugin;
    private final InstanceManager manager;
    private final SandboxSessions sessions;
    private final Map<UUID,String> borders=new ConcurrentHashMap<>();
    TownyInfoCommands(JavaPlugin plugin,InstanceManager manager,SandboxSessions sessions){this.plugin=plugin;this.manager=manager;this.sessions=sessions;}
    void register(){for(String name:List.of("town","nation","resident","plot")){var command=Objects.requireNonNull(plugin.getCommand(name));command.setExecutor(this);command.setTabCompleter(this);}plugin.getServer().getPluginManager().registerEvents(this,plugin);}
    private InstanceManager.Managed instance(Player player){
        var instance=manager.byWorld(player.getWorld()).orElseGet(()->{UUID siege=sessions.sessionId(player);return siege==null?null:manager.byId(siege).orElse(null);});
        if(instance==null)throw new IllegalStateException("Use these commands inside your siege instance.");
        return instance;
    }
    private TownyView view(Player player){return view(instance(player));}
    private TownyView view(InstanceManager.Managed instance){
        TownyView view=manager.townyView(instance);if(view==null)throw new IllegalStateException("Towny context has not been verified for this siege.");return view;
    }
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args){
        if(!(sender instanceof Player player)){sender.sendMessage("Read-only Towny information is available to players inside a siege.");return true;}
        if(!BackendScheduler.owns(player)){BackendScheduler.player(plugin,player,()->onCommand(sender,command,label,args),()->{});return true;}
        try{
            var instance=instance(player);TownyView view=view(instance);String action=args.length==0?"":args[0];
            switch(command.getName()){
                case "town"->{
                    if(action.equalsIgnoreCase("map")){map(player,view);break;}
                    if(action.equalsIgnoreCase("list")){heading(player,"Towns");view.towns.values().stream().sorted(Comparator.comparing(Town::name)).forEach(town->named(player,town.name(),"/town "+town.name()));break;}
                    if(Set.of("reslist","ranklist","plots").contains(action.toLowerCase(Locale.ROOT))){
                        Town town=args.length>1?find(view.towns.values(),args[1],Town::name,Town::id):view.home(player.getUniqueId());
                        if(town==null)throw new IllegalArgumentException("You have no home town.");
                        townDetail(player,view,town,action.toLowerCase(Locale.ROOT));break;
                    }
                    Town town=action.equalsIgnoreCase("here")?Optional.ofNullable(view.claim(player.getLocation().getBlockX(),player.getLocation().getBlockZ())).map(claim->view.towns.get(claim.townId())).orElse(null)
                            :action.isBlank()?view.home(player.getUniqueId()):find(view.towns.values(),action,Town::name,Town::id);
                    if(town==null){line(player,"Town","Wilderness or no home town");break;}
                    if(!nativeScreen(player,view,TownyScreens.Kind.TOWN,town.id()))showTown(player,view,town);
                    showSiegeProgress(player,instance,view,town.id());
                }
                case "nation"->{
                    if(action.equalsIgnoreCase("list")){heading(player,"Nations");view.nations.values().stream().sorted(Comparator.comparing(Nation::name)).forEach(nation->named(player,nation.name(),"/nation "+nation.name()));break;}
                    if(Set.of("townlist","allylist","enemylist","ranklist").contains(action.toLowerCase(Locale.ROOT))){
                        Nation nation=args.length>1?find(view.nations.values(),args[1],Nation::name,Nation::id):view.nation(view.home(player.getUniqueId()));
                        if(nation==null)throw new IllegalArgumentException("You have no nation.");
                        nationDetail(player,view,nation,action.toLowerCase(Locale.ROOT));break;
                    }
                    Nation nation=action.isBlank()?view.nation(view.home(player.getUniqueId())):find(view.nations.values(),action,Nation::name,Nation::id);
                    if(nation==null){line(player,"Nation","None");break;}
                    if(nativeScreen(player,view,TownyScreens.Kind.NATION,nation.id()))return true;
                    heading(player,nation.name());
                    line(player,"Towns",joinNames(nation.townIds(),view.towns,Town::name));
                    line(player,"Members",view.residents.values().stream().filter(resident->resident.townId()!=null&&nation.townIds().contains(resident.townId())).map(Resident::name).sorted().limit(80).collect(java.util.stream.Collectors.joining(", ")));
                    line(player,"Allies",joinNames(nation.allies().stream().filter(id->{Nation other=view.nations.get(id);return other!=null&&other.allies().contains(nation.id());}).collect(java.util.stream.Collectors.toSet()),view.nations,Nation::name));
                    line(player,"Enemies",joinNames(nation.enemies(),view.nations,Nation::name));
                }
                case "resident"->{Resident resident=action.isBlank()?view.residents.get(player.getUniqueId()):find(view.residents.values(),action,Resident::name,Resident::id);
                    if(resident==null)throw new IllegalArgumentException("Resident is not part of this siege's Towny context.");
                    if(nativeScreen(player,view,TownyScreens.Kind.RESIDENT,resident.id()))return true;
                    heading(player,resident.name());
                    Town home=resident.townId()==null?null:view.towns.get(resident.townId());Nation nation=view.nation(home);
                    line(player,"Town",home==null?"None":home.name());line(player,"Nation",nation==null?"None":nation.name());
                    line(player,"Town ranks",String.join(", ",resident.townRanks()));line(player,"Nation ranks",String.join(", ",resident.nationRanks()));
                    line(player,"Military",resident.townGuard()&&resident.nationSoldier()?"Town guard, nation soldier":resident.townGuard()?"Town guard":resident.nationSoldier()?"Nation soldier":"No issued military authorization");
                }
                case "plot"->{if(!action.isBlank()&&!Set.of("info","perm").contains(action.toLowerCase(Locale.ROOT)))throw new IllegalArgumentException("Siege Towny information is read-only. Use /plot info or /plot perm.");
                    Claim claim=view.claim(player.getLocation().getBlockX(),player.getLocation().getBlockZ());if(claim==null){line(player,"Plot","Wilderness");break;}
                    heading(player,view.towns.get(claim.townId()).name()+" · "+claim.plotType());
                    Resident owner=claim.ownerId()==null?null:view.residents.get(claim.ownerId());line(player,"Owner",owner==null?"Town owned":owner.name());
                    line(player,"PvP / fire / explosions",claim.pvp()+" / "+claim.fire()+" / "+claim.explosions());
                    for(Action kind:Action.values())line(player,kind.toString().toLowerCase(Locale.ROOT),view.allows(player.getUniqueId(),kind,claim.minX(),claim.minZ(),null)?"Allowed":"Protected");
                }
            }
            player.sendMessage(SiegeMessages.prefix(Component.text("Siege copy · Towny information is read-only",NamedTextColor.GRAY)));
        }catch(IllegalArgumentException|IllegalStateException error){player.sendMessage(SiegeMessages.prefix(Component.text(error.getMessage(),NamedTextColor.RED)));}
        return true;
    }
    private static boolean nativeScreen(Player player,TownyView view,TownyScreens.Kind kind,UUID id){
        var screen=TownyScreens.decode(view.projection.messages(),kind,id);
        screen.ifPresent(player::sendMessage);
        return screen.isPresent();
    }
    private void showSiegeProgress(Player player, InstanceManager.Managed instance, TownyView view, UUID townId) {
        var definition = manager.definition(instance);
        if (definition == null || !definition.townId().equals(townId)) return;
        var state = instance.engine().snapshot();
        var messages = view.projection.messages();
        Component details = Component.join(JoinConfiguration.newlines(),
                BattlePresentation.hudLines(definition, view.projection, state, System.currentTimeMillis()));
        Component title = SiegeMessages.localizedText(player.getLocale(), "status_sieged", messages, "&7", "&a", "&7");
        Component progress = SiegeMessages.localizedText(player.getLocale(), "hud_siege_progress", messages)
                .append(Component.text(state.battlesCompleted() + "/" + state.spec().rules().requiredBattleSessions(), NamedTextColor.GOLD));
        player.sendMessage(title.append(Component.space()).append(progress).hoverEvent(HoverEvent.showText(details)));
    }
    private static void townDetail(Player player,TownyView view,Town town,String action){
        heading(player,town.name()+" · "+switch(action){case "reslist"->"Residents";case "ranklist"->"Ranks";default->"Captured plots";});
        if(action.equals("reslist")){
            town.residentIds().stream().map(view.residents::get).filter(Objects::nonNull).sorted(Comparator.comparing(Resident::name))
                    .forEach(resident->named(player,resident.name(),"/resident "+resident.name()));
        }else if(action.equals("ranklist")){
            ranks(player,town.residentIds().stream().map(view.residents::get).filter(Objects::nonNull).toList(),false);
        }else{
            var counts=new TreeMap<String,Long>();
            view.projection.claims().stream().filter(claim->claim.townId().equals(town.id())).forEach(claim->counts.merge(claim.plotType(),1L,Long::sum));
            if(counts.isEmpty())line(player,"Captured plots","None");
            else counts.forEach((type,count)->line(player,type,count.toString()));
        }
    }
    private static void nationDetail(Player player,TownyView view,Nation nation,String action){
        heading(player,nation.name()+" · "+switch(action){case "townlist"->"Towns";case "allylist"->"Allies";case "enemylist"->"Enemies";default->"Ranks";});
        if(action.equals("townlist")){
            nation.townIds().stream().map(view.towns::get).filter(Objects::nonNull).sorted(Comparator.comparing(Town::name))
                    .forEach(town->named(player,town.name(),"/town "+town.name()));
        }else if(action.equals("ranklist")){
            ranks(player,view.residents.values().stream().filter(resident->resident.townId()!=null&&nation.townIds().contains(resident.townId())).toList(),true);
        }else{
            Set<UUID> ids=action.equals("allylist")?nation.allies():nation.enemies();
            if(ids.isEmpty())line(player,action.equals("allylist")?"Allies":"Enemies","None");
            else ids.stream().map(view.nations::get).filter(Objects::nonNull).sorted(Comparator.comparing(Nation::name))
                    .forEach(other->named(player,other.name(),"/nation "+other.name()));
        }
    }
    private static void ranks(Player player,Collection<Resident> residents,boolean nation){
        var holders=new TreeMap<String,List<String>>();
        for(Resident resident:residents)for(String rank:nation?resident.nationRanks():resident.townRanks())
            holders.computeIfAbsent(rank,ignored->new ArrayList<>()).add(resident.name());
        if(holders.isEmpty())line(player,"Ranks","None");
        else holders.forEach((rank,names)->line(player,rank,names.stream().sorted().collect(java.util.stream.Collectors.joining(", "))));
    }
    private void showTown(Player player,TownyView view,Town town){heading(player,town.name());Nation nation=view.nation(town);line(player,"Nation",nation==null?"None":nation.name());
        Resident mayor=town.mayorId()==null?null:view.residents.get(town.mayorId());line(player,"Mayor",mayor==null?"Unknown":mayor.name());
        line(player,"Members",joinNames(town.residentIds(),view.residents,Resident::name));line(player,"Peaceful",Boolean.toString(town.peaceful()));
        player.sendMessage(SiegeMessages.prefix(Component.text("[Claim map]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/town map"))));
    }
    private static <T> T find(Collection<T> values,String name,java.util.function.Function<T,String> label,java.util.function.Function<T,UUID> id){return values.stream().filter(value->label.apply(value).replace(' ','_').equalsIgnoreCase(name)||id.apply(value).toString().equalsIgnoreCase(name)).findFirst().orElseThrow(()->new IllegalArgumentException("Unknown siege town, nation or resident: "+name));}
    private static <T> String joinNames(Set<UUID> ids,Map<UUID,T> values,java.util.function.Function<T,String> name){String names=ids.stream().map(values::get).filter(Objects::nonNull).map(name).sorted().limit(80).collect(java.util.stream.Collectors.joining(", "));return names.isBlank()?"None":names;}
    private static void heading(Player player,String text){player.sendMessage(SiegeMessages.prefix(Component.text(text,NamedTextColor.GOLD)));}
    private static void line(Player player,String name,String text){player.sendMessage(Component.text(" > "+name+": ",NamedTextColor.DARK_GREEN).append(Component.text(text.isBlank()?"None":text,NamedTextColor.GREEN)));}
    private static void named(Player player,String name,String command){player.sendMessage(Component.text(name,NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand(command)).hoverEvent(HoverEvent.showText(Component.text("Read-only Towny information"))));}
    private void map(Player player,TownyView view){
        var at=player.getLocation();int cx=Math.floorDiv(at.getBlockX(),view.blockSize),cz=Math.floorDiv(at.getBlockZ(),view.blockSize);heading(player,"Towny claim map · north ↑");
        for(int z=-3;z<=3;z++){Component row=Component.empty();for(int x=-3;x<=3;x++){
            Claim claim=view.claim((cx+x)*view.blockSize,(cz+z)*view.blockSize);Town town=claim==null?null:view.towns.get(claim.townId());
            NamedTextColor color=town==null?NamedTextColor.GRAY:town.id().equals(Optional.ofNullable(view.home(player.getUniqueId())).map(Town::id).orElse(null))?NamedTextColor.GREEN:NamedTextColor.YELLOW;
            row=row.append(Component.text(x==0&&z==0?"+ ":town==null?"· ":"■ ",color).hoverEvent(HoverEvent.showText(Component.text(town==null?"Wilderness":town.name())))
                    .clickEvent(town==null?null:ClickEvent.runCommand("/town "+town.name())));
        }player.sendMessage(row);}
    }
    @Override public List<String> onTabComplete(CommandSender sender,Command command,String alias,String[] args){
        if(!(sender instanceof Player player)||args.length<1||args.length>2)return List.of();
        try{TownyView view=view(player);List<String> names=new ArrayList<>();switch(command.getName()){
            case "town"->{if(args.length==2&&!Set.of("reslist","ranklist","plots").contains(args[0].toLowerCase(Locale.ROOT)))return List.of();
                if(args.length==1)names.addAll(List.of("here","map","list","reslist","ranklist","plots"));view.towns.values().forEach(town->names.add(town.name().replace(' ','_')));}
            case "nation"->{if(args.length==2&&!Set.of("townlist","allylist","enemylist","ranklist").contains(args[0].toLowerCase(Locale.ROOT)))return List.of();
                if(args.length==1)names.addAll(List.of("list","townlist","allylist","enemylist","ranklist"));view.nations.values().forEach(nation->names.add(nation.name().replace(' ','_')));}
            case "resident"->{if(args.length!=1)return List.of();view.residents.values().forEach(resident->names.add(resident.name()));}
            case "plot"->{if(args.length!=1)return List.of();names.addAll(List.of("info","perm"));}}
            return RuntimeCommandUi.matching(names,args[args.length-1]);
        }catch(IllegalStateException ignored){return List.of();}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)public void moved(PlayerMoveEvent event){
        if(event.getTo()==null||!sessions.active(event.getPlayer())||event.getFrom().getBlockX()==event.getTo().getBlockX()&&event.getFrom().getBlockZ()==event.getTo().getBlockZ())return;
        try{Player player=event.getPlayer();TownyView view=view(player);Claim claim=view.claim(event.getTo().getBlockX(),event.getTo().getBlockZ());String town=claim==null?"wilderness":claim.townId().toString();
            String previous=borders.put(player.getUniqueId(),town);if(town.equals(previous))return;
            player.sendActionBar(SiegeMessages.prefix(Component.text(claim==null?"Wilderness":view.towns.get(claim.townId()).name(),claim==null?NamedTextColor.GRAY:NamedTextColor.GREEN)));
        }catch(IllegalStateException ignored){}
    }
    @EventHandler public void quit(PlayerQuitEvent event){borders.remove(event.getPlayer().getUniqueId());BattlePresentation.remove(event.getPlayer());}
}
