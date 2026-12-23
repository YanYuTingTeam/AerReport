package com.aermini.report.listeners;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;

import com.aermini.report.AerReport;
import com.aermini.report.managers.VolunteerManager;
import com.aermini.report.utils.RedisKeys;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;

import redis.clients.jedis.params.SetParams;

public class ChatListener implements Listener {
    private final AerReport plugin;
    public ChatListener(AerReport plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        plugin.getChatManager().recordMessage(
                event.getPlayer().getUniqueId(),
                event.getPlayer().getName(),
                event.getMessage()
        );
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoinMessage(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!player.hasPermission("aerreport.staff.main")) return;
        if (plugin.getDatabaseManager().isVolunteerPatrol(player.getUniqueId())) {
            player.setMetadata(VolunteerManager.PATROL_METADATA, new FixedMetadataValue(plugin, true));
            event.setJoinMessage(null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        plugin.getPlayerDataManager().recordPlayerJoin(player.getName());
        plugin.getBungeeManager().onPlayerJoin(player);
        plugin.getReportManager().updatePlayerInfo(
                player.getUniqueId(),
                player.getName(),
                plugin.getServerName(),
                true
        );

        String rawServer = plugin.getServerName();
        final String serverName = (rawServer == null || rawServer.trim().isEmpty()) ? "unknown" : rawServer;
        final java.util.UUID joinUuid = player.getUniqueId();
        final String joinName = player.getName();
        plugin.getDatabaseManager().asyncRun(() -> plugin.getRedisManager().run(j -> {
            j.set(RedisKeys.online(joinUuid), serverName, SetParams.setParams().ex(90));
            j.hset(RedisKeys.player(joinUuid), "name", joinName);
            j.hset(RedisKeys.player(joinUuid), "server", serverName);
        }));

        plugin.getVolunteerManager().hidePatrolsFrom(player);

        if (player.hasPermission("aerreport.staff.main")) {
            plugin.getDatabaseManager().asyncRun(() -> {
                boolean patrol = plugin.getVolunteerManager().syncPatrolFromDb(player);
                if (patrol) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!player.isOnline() || !plugin.isPatrolling(joinUuid)) return;
                        plugin.getVolunteerManager().applyPatrol(player);
                        plugin.getVolunteerManager().schedulePatrolReapply(player);
                        plugin.getGUIManager().hidePatrolFromReportMenus(player);
                    });
                }
            });

            plugin.getTrackingManager().restore(player, false);
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                plugin.getDatabaseManager().asyncRun(() -> {
                    int pending = plugin.getReportManager().getPendingReportCount();
                    if (pending > 0) {
                        String message = plugin.getConfigManager().getMessage("notification")
                                .replace("{waiting}", String.valueOf(pending));
                        TextComponent clickableMessage = new TextComponent(message);
                        clickableMessage.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/volunteer"));
                        clickableMessage.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                new TextComponent[]{new TextComponent("§7打开志愿者面板")}));
                        player.spigot().sendMessage(clickableMessage);
                    }
                });
                plugin.getTeleportManager().checkAndProcessTeleportRequest(player.getUniqueId());
                plugin.getVolunteerManager().checkAndRestoreFromObserverMode(player);
            }, 40L);
        } else {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                plugin.getVolunteerManager().checkAndRestoreFromObserverMode(player);
            }, 40L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        if (!plugin.getVolunteerManager().isPatrolling(player.getUniqueId())) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                plugin.getVolunteerManager().applyPatrol(player);
                plugin.getVolunteerManager().schedulePatrolReapply(player);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        if (!plugin.getVolunteerManager().isPatrolling(player.getUniqueId())) return;
        if (event.getNewGameMode() == GameMode.SPECTATOR) return;
        event.setCancelled(true);
        Bukkit.getScheduler().runTask(plugin, () -> player.setGameMode(GameMode.SPECTATOR));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onToggleFlight(PlayerToggleFlightEvent event) {
        Player player = event.getPlayer();
        if (!plugin.getVolunteerManager().isPatrolling(player.getUniqueId())) return;
        if (!event.isFlying()) {
            event.setCancelled(true);
            player.setFlying(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        java.util.UUID uuid = player.getUniqueId();
        if (plugin.getVolunteerManager().isPatrolling(uuid)) {
            event.setQuitMessage(null);
        }
        plugin.getTrackingManager().forget(player);
        plugin.getTrackingManager().targetLeft(uuid);
        plugin.getVolunteerManager().handleQuit(player);
        plugin.getPlayerDataManager().clearPlayerJoinTime(player.getName());
        plugin.getReportManager().updatePlayerInfo(
                uuid,
                player.getName(),
                plugin.getServerName(),
                false
        );
        plugin.getReportManager().cleanupPlayerData(uuid);
        plugin.getGUIManager().removeSelectedPlayer(uuid);
        plugin.getGUIManager().removePanelCache(uuid);
        plugin.getGUIManager().clearPlayerServerCache(uuid);

        plugin.getDatabaseManager().asyncRun(() ->
                plugin.getRedisManager().run(j -> j.del(RedisKeys.online(uuid))));
    }
}
