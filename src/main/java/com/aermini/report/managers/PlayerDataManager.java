package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.models.ReportTarget;
import com.aermini.report.utils.RedisKeys;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public class PlayerDataManager {
    private static final String CHANNEL = "aermonitor:main";
    private static final String RESOLVE = "resolveOnlinePlayer";
    private final AerReport plugin;
    private final Map<String, Long> playerJoinTimes = new ConcurrentHashMap<>();
    // 请求、响应和超时都在主线程处理。按名字查询还要区分同一玩家的多次请求。
    private final Map<UUID, List<Consumer<String>>> serverCallbacks = new HashMap<>();
    private final Map<String, PendingLookup> lookups = new HashMap<>();
    // 仅本次登录注册过的连接可接收断线通知，旧连接的包不能在重连后复用。
    private final Map<Player, String> disconnectTokens = new java.util.IdentityHashMap<>();

    private static final class PendingLookup {
        final Player requester;
        final String name;
        final BiConsumer<ReportTarget, Boolean> callback;

        PendingLookup(Player requester, String name, BiConsumer<ReportTarget, Boolean> callback) {
            this.requester = requester;
            this.name = name;
            this.callback = callback;
        }
    }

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

    private void setupChannel() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL,
                (channel, player, message) -> {
                    if (!CHANNEL.equals(channel)) return;
                    try {
                        DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));
                        String jsonStr = in.readUTF();
                        JsonObject resp = new JsonParser().parse(jsonStr).getAsJsonObject();

                        if ("reportDisconnect".equals(stringField(resp, "event"))) {
                            onMain(() -> receiveDisconnect(player, resp));
                        } else if (RESOLVE.equals(stringField(resp, "event"))) {
                            onMain(() -> receiveLookup(player, resp));
                        } else if ("reportTargetMoved".equals(stringField(resp, "event"))) {
                            String watch = stringField(resp, "watchId");
                            String target = stringField(resp, "uuid");
                            onMain(() -> plugin.getTrackingManager().moved(player, watch, target));
                        } else if (resp.has("uuid") && resp.has("server") && resp.get("server").isJsonObject()) {
                            String uuidStr = resp.get("uuid").getAsString();
                            UUID uuid = UUID.fromString(uuidStr);
                            JsonObject server = resp.getAsJsonObject("server");
                            String serverName = server.has("name") && !server.get("name").isJsonNull()
                                    ? server.get("name").getAsString() : null;
                            onMain(() -> finishServerQuery(uuid, serverName));
                        }
                    } catch (Exception e) {
                        plugin.getLogger().severe("处理aermonitor:main响应失败 -> " + e.getMessage());
                    }
                });
    }

    private void onMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) task.run();
        else Bukkit.getScheduler().runTask(plugin, task);
    }

    private void send(Player sender, JsonObject request) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new DataOutputStream(bytes).writeUTF(request.toString());
        sender.sendPluginMessage(plugin, CHANNEL, bytes.toByteArray());
    }

    public void registerDisconnectChannel(Player player) {
        if (!player.isOnline()) return;
        String token = disconnectTokens.computeIfAbsent(player, key -> UUID.randomUUID().toString());
        JsonObject ready = new JsonObject();
        ready.addProperty("event", "reportDisconnectReady");
        ready.addProperty("token", token);
        try {
            send(player, ready);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("注册代理离线通知失败 -> " + e.getMessage());
        }
    }

    public void unregisterDisconnectChannel(Player player) {
        disconnectTokens.remove(player);
    }

    private void receiveDisconnect(Player carrier, JsonObject message) {
        String token = disconnectTokens.get(carrier);
        if (token == null || !token.equals(stringField(message, "token"))) return;
        String rawId = stringField(message, "uuid");
        JsonElement time = message.get("at");
        if (rawId == null || rawId.length() != 36 || time == null || !time.isJsonPrimitive()
                || !time.getAsJsonPrimitive().isNumber()) return;
        final UUID id;
        final long at;
        try {
            id = UUID.fromString(rawId);
            at = Long.parseLong(time.getAsString());
        } catch (IllegalArgumentException invalid) {
            return;
        }
        // 无玩家的代理可能延后补发。按原始断线时间处理，绝不用接收时间代替。
        if (!id.toString().equalsIgnoreCase(rawId) || at <= 0 || at > System.currentTimeMillis() + 5000L) return;
        plugin.getTrackingManager().disconnect(id, at, () -> {
            if (!token.equals(disconnectTokens.get(carrier)) || !carrier.isOnline()) return;
            JsonObject ack = new JsonObject();
            ack.addProperty("event", "reportDisconnectAck");
            ack.addProperty("token", token);
            ack.addProperty("uuid", id.toString());
            ack.addProperty("at", at);
            try {
                send(carrier, ack);
            } catch (IOException | RuntimeException e) {
                plugin.getLogger().warning("回复代理离线通知失败 -> " + e.getMessage());
            }
        });
    }

    public void watchTarget(Player staff, String watchId, String targetUuid) {
        JsonObject request = new JsonObject();
        request.addProperty("event", targetUuid == null ? "unwatchReportTarget" : "watchReportTarget");
        request.addProperty("watchId", watchId);
        if (targetUuid != null) request.addProperty("uuid", targetUuid);
        try {
            send(staff, request);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("发送举报追踪订阅失败 -> " + e.getMessage());
        }
    }

    public void resolveOnlinePlayer(Player requester, String name, Consumer<ReportTarget> callback) {
        lookup(requester, name, (target, offline) -> callback.accept(target));
    }

    /** 仅代理明确返回 online=false 才允许跳过无接收人的历史举报播报。 */
    public void confirmOffline(Player requester, String name, Consumer<Boolean> callback) {
        lookup(requester, name, (target, offline) -> callback.accept(offline));
    }

    private void lookup(Player requester, String name, BiConsumer<ReportTarget, Boolean> callback) {
        onMain(() -> {
            if (!requester.isOnline() || name == null || name.trim().isEmpty() || name.length() > 64) {
                callback.accept(null, false);
                return;
            }
            String id = UUID.randomUUID().toString();
            JsonObject request = new JsonObject();
            request.addProperty("event", RESOLVE);
            request.addProperty("requestId", id);
            request.addProperty("name", name);
            lookups.put(id, new PendingLookup(requester, name, callback));
            try {
                send(requester, request);
            } catch (IOException | RuntimeException e) {
                plugin.getLogger().warning("发送跨服玩家查询失败 -> " + e.getMessage());
                failLookup(id);
                return;
            }
            Bukkit.getScheduler().runTaskLater(plugin, () -> failLookup(id), 40L);
        });
    }

    private void failLookup(String id) {
        PendingLookup pending = lookups.remove(id);
        if (pending != null) pending.callback.accept(null, false);
    }

    private void receiveLookup(Player sender, JsonObject response) {
        String id = stringField(response, "requestId");
        PendingLookup pending = lookups.get(id);
        if (pending == null || pending.requester != sender) return;
        lookups.remove(id);
        pending.callback.accept(sender.isOnline() ? parseTarget(response, pending.name) : null,
                sender.isOnline() && new JsonPrimitive(false).equals(response.get("online")));
    }

    private static String stringField(JsonObject obj, String key) {
        JsonElement value = obj.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private static ReportTarget parseTarget(JsonObject response, String expectedName) {
        if (!new JsonPrimitive(true).equals(response.get("online"))) return null;
        String name = stringField(response, "name");
        String uuid = stringField(response, "uuid");
        String server = stringField(response, "server");
        if (!expectedName.equalsIgnoreCase(name) || uuid == null || uuid.length() != 36
                || server == null || server.trim().isEmpty() || !server.equals(server.trim())
                || server.length() > 64 || "unknown".equalsIgnoreCase(server)) return null;
        try {
            UUID id = UUID.fromString(uuid);
            boolean pending = new JsonPrimitive(true).equals(response.get("reportDisconnectPending"));
            return id.toString().equalsIgnoreCase(uuid) ? new ReportTarget(id, name, server, pending) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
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
        onMain(() -> getPlayerServerByChannel(playerUuid, callback));
    }

    private void getPlayerServerByChannel(UUID playerUuid, Consumer<String> callback) {
        List<Consumer<String>> callbacks = serverCallbacks.computeIfAbsent(playerUuid, k -> new ArrayList<>());
        callbacks.add(callback);
        if (callbacks.size() > 1) return;
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            finishServerQuery(playerUuid, null);
            return;
        }
        try {
            JsonObject req = new JsonObject();
            req.addProperty("event", "getPlayerInfo");
            req.addProperty("uuid", playerUuid.toString());
            send(Bukkit.getOnlinePlayers().iterator().next(), req);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().severe("发送aermonitor:main查询失败 -> " + e.getMessage());
            finishServerQuery(playerUuid, null);
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (serverCallbacks.get(playerUuid) == callbacks) finishServerQuery(playerUuid, null);
        }, 40L);
    }

    private void finishServerQuery(UUID uuid, String server) {
        List<Consumer<String>> callbacks = serverCallbacks.remove(uuid);
        if (callbacks != null) callbacks.forEach(callback -> callback.accept(server));
    }

    public void notifyStaff(String permission, String message) {
        try {
            JsonObject req = new JsonObject();
            req.addProperty("event", "notifyStaff");
            req.addProperty("permission", permission);
            req.addProperty("message", message);

            if (!Bukkit.getOnlinePlayers().isEmpty()) {
                Player sender = Bukkit.getOnlinePlayers().iterator().next();
                send(sender, req);
            }
        } catch (IOException e) {
            plugin.getLogger().severe("发送notifyStaff失败 -> " + e.getMessage());
        }
    }
}
