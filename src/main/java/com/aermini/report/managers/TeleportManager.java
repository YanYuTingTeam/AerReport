package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.events.PatrolTeleportEvent;
import com.aermini.report.models.TeleportRequest;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.metadata.FixedMetadataValue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class TeleportManager {
    private static final String DIRECT_TELEPORT = "aerreport:direct-teleport";
    private static final long REQUEST_LIFETIME_MS = 30_000L;
    private final AerReport plugin;
    private final DatabaseManager db;
    private final Map<UUID, GameMode> originalGameModes = new HashMap<>();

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
                if (!isSameServer) {
                    Player staff = plugin.getServer().getPlayer(UUID.fromString(staffUuid));
                    if (staff != null && staff.isOnline()) {
                        saveAndSetSpectatorMode(staff);
                        // 实时传送只在到达后执行一次配置命令。
                        if (!"current".equals(teleportType)) executeTeleportCommands(staff, targetName);
                    }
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

    public void processTeleportRequest(Player staff) {
        UUID staffId = staff.getUniqueId();
        db.asyncRun(() -> {
            TeleportRequest request = takeLatestRequest(staffId);
            if (request == null || !plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!staff.isOnline() || Bukkit.getPlayer(staffId) != staff
                        || !staff.hasPermission("aerreport.staff.main") || !plugin.isPatrolling(staffId)) return;
                String server = plugin.getServerName();
                if (!"unknown".equalsIgnoreCase(server) && !request.getTargetServer().equalsIgnoreCase(server)) return;
                UUID targetId;
                try {
                    targetId = UUID.fromString(request.getTargetUuid());
                } catch (IllegalArgumentException invalid) {
                    staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
                    return;
                }
                if ("current".equals(request.getTeleportType())) {
                    teleportToPlayer(staff, targetId);
                } else if ("report_time".equals(request.getTeleportType())) {
                    teleportToReportLocation(staff, targetId, request);
                }
            });
        });
    }

    // 在传送前一次性领取最新请求，并作废更早的点击。目标不在或传送被取消时不会留到下次进服。
    private TeleportRequest takeLatestRequest(UUID staffId) {
        String table = db.getTablePrefix() + "teleport";
        String sql = "SELECT * FROM " + table +
                " WHERE staff_uuid=? AND processed=FALSE AND created_time>=? ORDER BY id DESC LIMIT 1";
        try (Connection conn = db.getConnection(); PreparedStatement select = conn.prepareStatement(sql)) {
            select.setString(1, staffId.toString());
            select.setLong(2, System.currentTimeMillis() - REQUEST_LIFETIME_MS);
            TeleportRequest request;
            try (ResultSet rs = select.executeQuery()) {
                if (!rs.next()) return null;
                request = TeleportRequest.fromResultSet(rs);
            }
            try (PreparedStatement take = conn.prepareStatement("UPDATE " + table +
                    " SET processed=TRUE WHERE staff_uuid=? AND processed=FALSE AND id<=?")) {
                take.setString(1, staffId.toString());
                take.setInt(2, request.getId());
                return take.executeUpdate() > 0 ? request : null;
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("领取传送请求失败 -> " + e.getMessage());
            return null;
        }
    }

    private void teleportToPlayer(Player staff, UUID targetId) {
        Player target = Bukkit.getPlayer(targetId);
        if (target == null || !target.isOnline()) {
            staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
            return;
        }
        saveAndSetSpectatorMode(staff);
        executeTeleportCommands(staff, target.getName());
        // 只标记本次跨服实时传送，便于 BedwarsRel 同步切房，不影响其他 TP 和自动跟服。
        staff.setMetadata(DIRECT_TELEPORT, new FixedMetadataValue(plugin, true));
        boolean teleported;
        try {
            teleported = staff.teleport(target.getLocation());
        } finally {
            staff.removeMetadata(DIRECT_TELEPORT, plugin);
        }
        // 监听器发起的新传送不能继承这一次的跨服标记。
        if (teleported) {
            plugin.getServer().getPluginManager().callEvent(
                    new PatrolTeleportEvent(staff, targetId, PatrolTeleportEvent.Cause.CURRENT));
        }
        staff.sendMessage(plugin.getConfigManager().getMessage(teleported ? "teleport.success-current" : "teleport.fail"));
    }

    private void teleportToReportLocation(Player staff, UUID targetId, TeleportRequest request) {
        saveAndSetSpectatorMode(staff);
        executeTeleportCommands(staff, request.getTargetName());
        if (request.getTargetX() == 0 && request.getTargetY() == 0 && request.getTargetZ() == 0) {
            staff.sendMessage(plugin.getConfigManager().getMessage("teleport.fail"));
            return;
        }
        World world = Bukkit.getWorld(request.getTargetWorld());
        if (world == null) {
            Map<String, String> placeholders = new HashMap<>();
            placeholders.put("world", request.getTargetWorld());
            staff.sendMessage(plugin.getConfigManager().getMessage("teleport.world-not-found", placeholders));
            return;
        }
        Location loc = new Location(world, request.getTargetX(), request.getTargetY(), request.getTargetZ());
        boolean teleported = staff.teleport(loc);
        if (teleported) {
            plugin.getServer().getPluginManager().callEvent(
                    new PatrolTeleportEvent(staff, targetId, PatrolTeleportEvent.Cause.REPORT_TIME));
        }
        staff.sendMessage(plugin.getConfigManager().getMessage(
                teleported ? "teleport.success-report-time" : "teleport.fail"));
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

    public void cleanupExpiredRequests() {
        long expireTime = System.currentTimeMillis() - 3600000; // 1h留存
        String sql = "DELETE FROM " + db.getTablePrefix() + "teleport WHERE created_time < ? OR processed = ?";
        try {
            db.update(sql, expireTime, true);
        } catch (SQLException e) {
            plugin.getLogger().severe("清理传送请求失败 -> " + e.getMessage());
        }
    }
}
