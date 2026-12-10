package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.models.PlayerInfo;
import com.aermini.report.utils.RedisKeys;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class PlayerDataManager {
    private final AerReport plugin;
    private final Map<UUID, Object> pendingMenuRequests = new ConcurrentHashMap<>();
    private Map<String, Long> playerJoinTimes = new ConcurrentHashMap<>();
    private Map<UUID, List<Consumer<String>>> serverCallbacks = new ConcurrentHashMap<>();

    public PlayerDataManager(AerReport plugin) {
        this.plugin = plugin;
        setupChannel();
    }

    public void recordPlayerJoin(String playerName) {
        playerJoinTimes.put(playerName, System.currentTimeMillis());
    }

    public long getPlayerJoinTime(String playerName) {
        return playerJoinTimes.getOrDefault(playerName, 0L);
    }

    public void clearPlayerJoinTime(String playerName) {
        playerJoinTimes.remove(playerName);
    }

    public void cancelTargetLookup(UUID viewerId) {
        pendingMenuRequests.remove(viewerId);
    }

    public Object beginMenuRequest(UUID viewerId) {
        Object request = new Object();
        pendingMenuRequests.put(viewerId, request);
        return request;
    }

    public boolean finishMenuRequest(UUID viewerId, Object request) {
        return pendingMenuRequests.remove(viewerId, request);
    }

    public void resolveTarget(Player viewer, String name, Consumer<PlayerInfo> onFound) {
        UUID viewerId = viewer.getUniqueId();
        cancelTargetLookup(viewerId);
        Player local = Bukkit.getPlayerExact(name);
        if (local != null) {
            PlayerInfo target = new PlayerInfo();
            target.setUuid(local.getUniqueId().toString());
            target.setName(local.getName());
            onFound.accept(target);
            return;
        }

        Object request = beginMenuRequest(viewerId);
        plugin.getDatabaseManager().asyncRun(() -> {
            PlayerInfo result = null;
            String message = "common.target-not-found";
            try {
                result = findTargetByName(name);
            } catch (SQLException e) {
                plugin.getLogger().warning("查询举报目标失败 -> " + e.getMessage());
                message = "common.unknown-error";
            }
            PlayerInfo target = result;
            String error = message;
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!finishMenuRequest(viewerId, request) || !viewer.isOnline()) return;
                if (target == null) viewer.sendMessage(plugin.getConfigManager().getMessage(error));
                else onFound.accept(target);
            });
        });
    }

    private PlayerInfo findTargetByName(String name) throws SQLException {
        DatabaseManager db = plugin.getDatabaseManager();
        String sql = "SELECT uuid, name FROM " + db.getTablePrefix() + "players WHERE name = ?";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, name);
            try (ResultSet rs = stmt.executeQuery()) {
                PlayerInfo target = null;
                while (rs.next()) {
                    String storedName = rs.getString("name");
                    if (!name.equalsIgnoreCase(storedName)) continue;
                    if (target != null) return null;
                    target = new PlayerInfo();
                    target.setUuid(rs.getString("uuid"));
                    target.setName(storedName);
                }
                return target;
            }
        }
    }

    private void setupChannel() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, "aermonitor:main");
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, "aermonitor:main",
                (channel, player, message) -> {
                    if (!"aermonitor:main".equals(channel)) return;
                    try {
                        DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));
                        String jsonStr = in.readUTF();
                        JsonObject resp = new JsonParser().parse(jsonStr).getAsJsonObject();

                        if (resp.has("uuid") && resp.has("server")) {
                            String uuidStr = resp.get("uuid").getAsString();
                            UUID uuid = UUID.fromString(uuidStr);
                            JsonObject server = resp.getAsJsonObject("server");
                            String serverName = server.has("name") && !server.get("name").isJsonNull()
                                    ? server.get("name").getAsString() : null;
                            List<Consumer<String>> callbacks = serverCallbacks.remove(uuid);
                            if (callbacks != null) {
                                synchronized (callbacks) {
                                    for (Consumer<String> cb : callbacks) cb.accept(serverName);
                                }
                            }
                        }
                    } catch (Exception e) {
                        plugin.getLogger().severe("处理aermonitor:main响应失败 -> " + e.getMessage());
                    }
                });
    }

    public void getPlayerServer(UUID playerUuid, Consumer<String> callback) {
        if (plugin.getRedisManager() != null && plugin.getRedisManager().isAvailable()) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                String server = plugin.getRedisManager().call(j -> j.get(RedisKeys.online(playerUuid)), null);
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (server != null && !server.isEmpty() && !"unknown".equals(server)) {
                        callback.accept(server);
                        return;
                    }
                    getPlayerServerByChannel(playerUuid, callback);
                });
            });
            return;
        }
        getPlayerServerByChannel(playerUuid, callback);
    }

    private void getPlayerServerByChannel(UUID playerUuid, Consumer<String> callback) {
        List<Consumer<String>> callbacks = serverCallbacks.computeIfAbsent(playerUuid,
                k -> Collections.synchronizedList(new ArrayList<>()));
        boolean needSend;
        synchronized (callbacks) {
            needSend = callbacks.isEmpty();
            callbacks.add(callback);
        }
        if (!needSend) return;
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(b);

            JsonObject req = new JsonObject();
            req.addProperty("event", "getPlayerInfo");
            req.addProperty("uuid", playerUuid.toString());
            out.writeUTF(req.toString());

            if (!Bukkit.getOnlinePlayers().isEmpty()) {
                Player sender = Bukkit.getOnlinePlayers().iterator().next();
                sender.sendPluginMessage(plugin, "aermonitor:main", b.toByteArray());
            } else {
                List<Consumer<String>> cbs = serverCallbacks.remove(playerUuid);
                if (cbs != null) synchronized (cbs) { for (Consumer<String> cb : cbs) cb.accept(null); }
                return;
            }
        } catch (IOException e) {
            plugin.getLogger().severe("发送aermonitor:main查询失败 -> " + e.getMessage());
            List<Consumer<String>> cbs = serverCallbacks.remove(playerUuid);
            if (cbs != null) synchronized (cbs) { for (Consumer<String> cb : cbs) cb.accept(null); }
            return;
        }
        // timeout 40ticks(2s)
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            List<Consumer<String>> cbs = serverCallbacks.remove(playerUuid);
            if (cbs != null) synchronized (cbs) { for (Consumer<String> cb : cbs) cb.accept(null); }
        }, 40L);
    }

    public void notifyStaff(String permission, String message) {
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(b);

            JsonObject req = new JsonObject();
            req.addProperty("event", "notifyStaff");
            req.addProperty("permission", permission);
            req.addProperty("message", message);
            out.writeUTF(req.toString());

            if (!Bukkit.getOnlinePlayers().isEmpty()) {
                Player sender = Bukkit.getOnlinePlayers().iterator().next();
                sender.sendPluginMessage(plugin, "aermonitor:main", b.toByteArray());
            }
        } catch (IOException e) {
            plugin.getLogger().severe("发送notifyStaff失败 -> " + e.getMessage());
        }
    }
}
