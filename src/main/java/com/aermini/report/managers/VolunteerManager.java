package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.utils.RedisKeys;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.metadata.FixedMetadataValue;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class VolunteerManager {
    public static final String PATROL_METADATA = "aerreport:patrol";

    private final AerReport plugin;
    private final DatabaseManager databaseManager;
    private final Map<UUID, org.bukkit.Location> originalLocations = new HashMap<>();
    private final java.util.Set<UUID> patrolSet = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // 以下状态只在主线程使用。手动切换、退出或重新登录都会使旧的入服查询失效。
    private final Map<UUID, Object> pendingRestores = new HashMap<>();
    private boolean visibilityCheckPending;

    public VolunteerManager(AerReport plugin) {
        this.plugin = plugin;
        this.databaseManager = plugin.getDatabaseManager();
    }

    public void enterObserverMode(Player player, String originalServer) {
        final UUID uuid = player.getUniqueId();
        final String playerName = player.getName();
        originalLocations.put(uuid, player.getLocation().clone());
        databaseManager.asyncRun(() -> {
            String oldServer = databaseManager.getVolunteerOriginalServer(uuid);
            if (oldServer == null) {
                databaseManager.saveVolunteerState(uuid, playerName, originalServer);
            }
        });
    }

    public boolean exitObserverMode(Player player) {
        UUID uuid = player.getUniqueId();
        boolean wasPatrol = isPatrolling(uuid);
        if (wasPatrol) exitPatrol(player);
        originalLocations.remove(uuid);
        databaseManager.asyncRun(() -> databaseManager.removeVolunteerState(uuid));
        return true;
    }

    public void restoreAfterProcess(Player player) {
    }

    public void checkAndRestoreFromObserverMode(Player player) {
        UUID uuid = player.getUniqueId();
        databaseManager.asyncRun(() -> {
            boolean pending = databaseManager.isVolunteerPendingExit(uuid);
            if (pending) {
                databaseManager.setVolunteerPendingExit(uuid, false);
            }
        });
    }

    public boolean isInObserverMode(UUID playerUuid) {
        return originalLocations.containsKey(playerUuid);
    }

    public void markPatrolling(Player player) {
        patrolSet.add(player.getUniqueId());
        player.setMetadata(PATROL_METADATA, new FixedMetadataValue(plugin, true));
    }

    public void enterPatrol(Player player) {
        UUID uuid = player.getUniqueId();
        pendingRestores.remove(uuid);
        markPatrolling(player);
        refreshPatrolVisibility(null, false);
        databaseManager.asyncRun(() -> {
            try {
                plugin.getRedisManager().run(j -> j.hset(RedisKeys.player(uuid), "patrol", "1"));
            } catch (Exception ignored) {
            }
            databaseManager.setVolunteerPatrol(uuid, true);
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                applyPatrol(player);
            });
        });
        plugin.getGUIManager().hidePatrolFromReportMenus(player);
    }

    public void exitPatrol(Player player) {
        UUID uuid = player.getUniqueId();
        pendingRestores.remove(uuid);
        patrolSet.remove(uuid);
        revertPatrol(player);
        databaseManager.asyncRun(() -> {
            try {
                plugin.getRedisManager().run(j -> j.hset(RedisKeys.player(uuid), "patrol", "0"));
            } catch (Exception ignored) {
            }
            databaseManager.setVolunteerPatrol(uuid, false);
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline() || isPatrolling(uuid)) return;
                executeExitCommands(player);
                String returnServer = plugin.getConfigManager().getReturnServer();
                if (returnServer != null && !returnServer.isEmpty()) {
                    Map<String, String> placeholders = new HashMap<>();
                    placeholders.put("server", returnServer);
                    player.sendMessage(plugin.getConfigManager().getMessage("volunteer.exit-success", placeholders));
                    plugin.getBungeeManager().sendToServer(player, returnServer);
                }
            });
        });
    }

    public void handleQuit(Player player) {
        UUID uuid = player.getUniqueId();
        pendingRestores.remove(uuid);
        player.removeMetadata(PATROL_METADATA, plugin);
        patrolSet.remove(uuid);
        originalLocations.remove(uuid);
        // Quit 触发时 Bukkit 的在线集合可能仍包含即将离开的玩家。
        refreshAfterPlayerChange(player);
    }

    public boolean isPatrolling(UUID uuid) {
        return patrolSet.contains(uuid);
    }

    public void removeAllPatrolMetadata() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.removeMetadata(PATROL_METADATA, plugin);
        }
    }

    public void restorePatrol(Player player) {
        UUID uuid = player.getUniqueId();
        Object request = new Object();
        pendingRestores.put(uuid, request);
        databaseManager.asyncRun(() -> {
            Boolean patrol = readPatrol(uuid);
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!pendingRestores.remove(uuid, request) || !player.isOnline()) return;
                if (!player.hasPermission("aerreport.staff.main") || Boolean.FALSE.equals(patrol)) {
                    if (patrolSet.remove(uuid)) revertPatrol(player);
                    return;
                }
                if (Boolean.TRUE.equals(patrol)) patrolSet.add(uuid);
                if (!isPatrolling(uuid)) return;
                applyPatrol(player);
                schedulePatrolReapply(player);
                plugin.getGUIManager().hidePatrolFromReportMenus(player);
            });
        });
    }

    private Boolean readPatrol(UUID uuid) {
        Boolean patrol = databaseManager.queryVolunteerPatrolOrNull(uuid);
        if (patrol != null) {
            if (plugin.isEnabled()) {
                final String value = patrol ? "1" : "0";
                try {
                    plugin.getRedisManager().run(j -> j.hset(RedisKeys.player(uuid), "patrol", value));
                } catch (Exception ignored) {
                }
            }
        } else {
            try {
                String cached = plugin.getRedisManager().call(j -> j.hget(RedisKeys.player(uuid), "patrol"), null);
                if ("1".equals(cached)) patrol = Boolean.TRUE;
                else if ("0".equals(cached)) patrol = Boolean.FALSE;
            } catch (Exception ignored) {
            }
        }
        return patrol;
    }

    public void applyPatrol(Player patrolPlayer) {
        if (patrolPlayer == null || !patrolPlayer.isOnline() || !patrolSet.contains(patrolPlayer.getUniqueId())) return;
        patrolPlayer.setGameMode(GameMode.SPECTATOR);
        patrolPlayer.setAllowFlight(true);
        patrolPlayer.setFlying(true);
        patrolPlayer.setMetadata(PATROL_METADATA, new FixedMetadataValue(plugin, true));
        refreshPatrolVisibility(null, false);
    }

    public void revertPatrol(Player patrolPlayer) {
        if (patrolPlayer == null || !patrolPlayer.isOnline()) return;
        if (patrolPlayer.getGameMode() == GameMode.SPECTATOR) patrolPlayer.setGameMode(GameMode.SURVIVAL);
        patrolPlayer.setFlying(false);
        patrolPlayer.setAllowFlight(false);
        patrolPlayer.removeMetadata(PATROL_METADATA, plugin);
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (other.getUniqueId().equals(patrolPlayer.getUniqueId())) continue;
            other.showPlayer(patrolPlayer);
            // 退出巡查后，该玩家也要立即失去对其余巡查者的可见性。
            if (isPatrolling(other.getUniqueId())) patrolPlayer.hidePlayer(other);
        }
    }

    public void schedulePatrolReapply(Player player) {
        final UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && patrolSet.contains(uuid)) applyPatrol(player);
        }, 20L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && patrolSet.contains(uuid)) applyPatrol(player);
        }, 40L);
    }

    public void refreshOnJoin() {
        refreshAfterPlayerChange(null);
    }

    private void refreshAfterPlayerChange(Player leaving) {
        if (patrolSet.isEmpty()) return;
        refreshPatrolVisibility(leaving, false);
        if (visibilityCheckPending) return;
        visibilityCheckPending = true;
        // BedwarsRel 等插件可能在进出服后的 1～15 tick 重设可见性。合并同一 tick 的复查。
        Bukkit.getScheduler().runTask(plugin, () -> {
            visibilityCheckPending = false;
            refreshPatrolVisibility(null, true);
            Bukkit.getScheduler().runTaskLater(plugin, () -> refreshPatrolVisibility(null, true), 20L);
        });
    }

    private void refreshPatrolVisibility(Player leaving, boolean onlyChanged) {
        if (patrolSet.isEmpty()) return;
        Collection<? extends Player> online = Bukkit.getOnlinePlayers();
        for (Player patrol : online) {
            if (patrol == leaving || !patrol.isOnline() || !isPatrolling(patrol.getUniqueId())) continue;
            for (Player viewer : online) {
                if (viewer == leaving || !viewer.isOnline() || viewer.getUniqueId().equals(patrol.getUniqueId())) continue;
                if (isPatrolling(viewer.getUniqueId())) {
                    // 刚开启巡查的玩家可能已被旧逻辑或其他插件隐藏了同伴。
                    if (!viewer.canSee(patrol)) viewer.showPlayer(patrol);
                } else if (!onlyChanged || viewer.canSee(patrol)) {
                    viewer.hidePlayer(patrol);
                }
            }
        }
    }

    public void enforcePatrolGameMode(Player patrolPlayer) {
        if (patrolPlayer == null) return;
        if (!patrolSet.contains(patrolPlayer.getUniqueId())) return;
        if (patrolPlayer.getGameMode() != GameMode.SPECTATOR) {
            patrolPlayer.setGameMode(GameMode.SPECTATOR);
        }
    }

    private void executeExitCommands(Player player) {
        List<String> cmds = plugin.getConfigManager().getExitObserverCommands();
        for (String cmd : cmds) {
            cmd = cmd.replace("{player}", player.getName());
            if (cmd.startsWith("[CONSOLE] ")) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.substring("[CONSOLE] ".length()));
            } else if (cmd.startsWith("[COMMAND] ")) {
                boolean wasOp = player.isOp();
                try {
                    player.setOp(true);
                    player.performCommand(cmd.substring("[COMMAND] ".length()));
                } finally {
                    player.setOp(wasOp);
                }
            } else if (cmd.startsWith("[CMD] ")) {
                player.performCommand(cmd.substring("[CMD] ".length()));
            }
        }
    }
}
