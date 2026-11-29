package com.earthpol.siege.bridge.paper;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;

import java.util.Set;
import java.util.UUID;

/** A public reader, deliberately neither Player nor ConsoleCommandSender and never elevated. */
final class PublicTownyViewer implements CommandSender {
    private final Spigot spigot = new Spigot();
    @Override public Server getServer() { return Bukkit.getServer(); }
    @Override public String getName() { return "SiegePublicStatus"; }
    @Override public Component name() { return Component.text(getName()); }
    @Override public boolean isOp() { return false; }
    @Override public void setOp(boolean value) { throw new UnsupportedOperationException("Read-only public viewer"); }
    @Override public boolean isPermissionSet(String permission) { return true; }
    @Override public boolean isPermissionSet(Permission permission) { return true; }
    @Override public boolean hasPermission(String permission) { return false; }
    @Override public boolean hasPermission(Permission permission) { return false; }
    @Override public Set<PermissionAttachmentInfo> getEffectivePermissions() { return Set.of(); }
    @Override public PermissionAttachment addAttachment(Plugin plugin) { throw readOnly(); }
    @Override public PermissionAttachment addAttachment(Plugin plugin, int ticks) { throw readOnly(); }
    @Override public PermissionAttachment addAttachment(Plugin plugin, String name, boolean value) { throw readOnly(); }
    @Override public PermissionAttachment addAttachment(Plugin plugin, String name, boolean value, int ticks) { throw readOnly(); }
    @Override public void removeAttachment(PermissionAttachment attachment) { throw readOnly(); }
    @Override public void recalculatePermissions() { }
    @Override public void sendMessage(String message) { }
    @Override public void sendMessage(String... messages) { }
    @Override public void sendMessage(UUID sender, String message) { }
    @Override public void sendMessage(UUID sender, String... messages) { }
    @Override public Spigot spigot() { return spigot; }
    private static UnsupportedOperationException readOnly() { return new UnsupportedOperationException("Read-only public viewer"); }
}
