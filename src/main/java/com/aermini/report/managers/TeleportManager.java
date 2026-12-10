package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.models.TeleportRequest;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class TeleportManager {
    private final AerReport plugin;
    private final DatabaseManager db;
    private final Map<UUID, GameMode> originalGameModes = new HashMap<>();
    private final Map<Integer, Long> deliveredRequests = new ConcurrentHashMap<>();

    public TeleportManager(AerReport plugin) {
        this.plugin = plugin;
        this.db = plugin.getDatabaseManager();
    }

    public void createTeleportRequest(String staffUuid, String targetUuid, String targetName,
                                     String targetServer, double x, double y, double z, 
                                     String world, String teleportType, boolean isSameServer) {
        createTeleportRequest(staffUuid, targetUuid, targetName, targetServer, x, y, z, world, teleportType, isSameServer, null);
    }

    public void createTeleportRequest(String staffUuid, String targetUuid, String targetName,
                                     String targetServer, double x, double y, double z,
                                     String world, String teleportType, boolean isSameServer, Runnable afterSave) {
        long time = System.currentTimeMillis();
        String sql = "INSERT INTO " + db.getTablePrefix() + "teleport " +
                "(staff_uuid, target_uuid, target_name, target_server, target_x, target_y, target_z, " +
                "target_world, teleport_type, created_time, processed) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        db.asyncRun(() -> {
            boolean success = true;
            try {
                db.update(sql, staffUuid, targetUuid, targetName, targetServer, x, y, z, world, teleportType, time, false);
            } catch (SQLException e) {
                success = false;
                plugin.getLogger().severe("创建传送请求失败 -> " + e.getMessage());
            }
            final boolean saved = success;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!plugin.isEnabled()) return;
                if (!saved) {
                    Player staff = plugin.getServer().getPlayer(UUID.fromString(staffUuid));
                    if (staff != null && staff.isOnline()) {
                        staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
                    }
                    return;
                }
                if (afterSave != null) afterSave.run();
            });
        });
    }
    
    public void saveAndSetSpectatorMode(Player player) {
        if (!originalGameModes.containsKey(player.getUniqueId())) {
            originalGameModes.put(player.getUniqueId(), player.getGameMode());
        }
        player.setGameMode(GameMode.SPECTATOR);
    }

    public void restoreGameMode(Player player) {
        GameMode original = originalGameModes.remove(player.getUniqueId());
        if (original != null) player.setGameMode(original);
    }
    
    public boolean isInObserverMode(UUID playerUuid) {
        return originalGameModes.containsKey(playerUuid);
    }

    public void checkAndProcessTeleportRequest(UUID staffUuid) {
        Player staff = Bukkit.getPlayer(staffUuid);
        if (staff == null) return;
        if ("unknown".equals(plugin.getServerName())) {
            plugin.getBungeeManager().getServerName(name -> {
                if (staff.isOnline()) processTeleportRequest(staff);
            });
        } else {
            processTeleportRequest(staff);
        }
    }

    private TeleportRequest getPendingRequest(String staffUuid, String server) {
        String sql = "SELECT * FROM " + db.getTablePrefix() + "teleport " +
                "WHERE staff_uuid = ? AND target_server = ? AND processed = ? ORDER BY created_time DESC, id DESC LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, staffUuid);
            stmt.setString(2, server);
            stmt.setBoolean(3, false);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return TeleportRequest.fromResultSet(rs);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取传送请求失败 -> " + e.getMessage());
        }
        return null;
    }

    public void getPendingRequestAsync(UUID staffUuid, Consumer<TeleportRequest> callback) {
        String server = plugin.getServerName();
        db.asyncRun(() -> {
            TeleportRequest request = getPendingRequest(staffUuid.toString(), server);
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> callback.accept(request));
        });
    }

    public void processTeleportRequest(Player player) {
        getPendingRequestAsync(player.getUniqueId(), request -> {
            if (request == null || !player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player
                    || !player.hasPermission("aerreport.staff.main") || !request.getTargetServer().equals(plugin.getServerName())) return;
            if (Long.valueOf(request.getCreatedTime()).equals(deliveredRequests.get(request.getId()))) {
                // A concurrent lookup or a failed database acknowledgement must not repeat the commands.
                markRequestProcessed(request.getId());
                return;
            }
            if (teleportToRequest(player, request)) {
                deliveredRequests.put(request.getId(), request.getCreatedTime());
                try {
                    executeTeleportCommands(player, request.getTargetName());
                } finally {
                    markRequestProcessed(request.getId());
                }
            }
        });
    }

    private boolean teleportToRequest(Player staff, TeleportRequest request) {
        Location location;
        String message;
        Player target = "current".equals(request.getTeleportType()) ? Bukkit.getPlayer(UUID.fromString(request.getTargetUuid())) : null;
        if (target != null && target.isOnline()) {
            location = target.getLocation();
            message = "teleport.success-current";
        } else if (request.getTargetX() != 0 || request.getTargetY() != 0 || request.getTargetZ() != 0) {
            String worldName = request.getTargetWorld();
            World world = worldName == null ? null : Bukkit.getWorld(worldName);
            if (world == null) {
                Map<String, String> placeholders = new HashMap<>();
                placeholders.put("world", worldName == null ? "" : worldName);
                staff.sendMessage(plugin.getConfigManager().getMessage("teleport.world-not-found", placeholders));
                return false;
            }
            location = new Location(world, request.getTargetX(), request.getTargetY(), request.getTargetZ());
            message = "teleport.success-report-time";
        } else {
            staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
            return false;
        }
        if (!staff.teleport(location)) {
            staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
            return false;
        }
        if (target != null && target.isOnline()) {
            plugin.getBungeeManager().observeTargetGame(staff, target);
            Location targetLocation = target.getLocation();
            if (!targetLocation.equals(staff.getLocation()) && !staff.teleport(targetLocation)) {
                staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
                return false;
            }
        }
        saveAndSetSpectatorMode(staff);
        staff.sendMessage(plugin.getConfigManager().getMessage(message));
        return true;
    }
    
    private void executeTeleportCommands(Player player, String targetPlayer) {
        // [COMMAND] op | [CMD] player | [CONSOLE]
        java.util.List<String> commands = plugin.getConfigManager().getSpecCommands();
        if (commands == null || commands.isEmpty()) return;
        for (String cmd : commands) {
            String formattedCmd = cmd;
            boolean consoleExecute = false;
            if (formattedCmd.startsWith("[CONSOLE] ")) {
                consoleExecute = true;
                formattedCmd = formattedCmd.substring(10);
            } else if (formattedCmd.startsWith("[COMMAND] ")) {
                formattedCmd = formattedCmd.substring(10);
            } else if (formattedCmd.startsWith("[CMD] ")) {
                formattedCmd = formattedCmd.substring(6);
            }
            formattedCmd = formattedCmd.replace("{player}", player.getName());
            formattedCmd = formattedCmd.replace("{tplayer}", targetPlayer);
            if (consoleExecute) {
                plugin.getServer().dispatchCommand(plugin.getServer().getConsoleSender(), formattedCmd);
            } else {
                player.performCommand(formattedCmd);
            }
        }
    }

    private void markRequestProcessed(int requestId) {
        String sql = "UPDATE " + db.getTablePrefix() + "teleport SET processed = ? WHERE id = ?";
        db.asyncRun(() -> {
            try {
                db.update(sql, true, requestId);
            } catch (SQLException e) {
                plugin.getLogger().severe("标记传送请求失败 -> " + e.getMessage());
            }
        });
    }

    public void cleanupExpiredRequests() {
        long expireTime = System.currentTimeMillis() - 3600000; // 1h留存
        deliveredRequests.values().removeIf(time -> time < expireTime);
        String sql = "DELETE FROM " + db.getTablePrefix() + "teleport WHERE created_time < ? OR processed = ?";
        try {
            db.update(sql, expireTime, true);
        } catch (SQLException e) {
            plugin.getLogger().severe("清理传送请求失败 -> " + e.getMessage());
        }
    }
}
