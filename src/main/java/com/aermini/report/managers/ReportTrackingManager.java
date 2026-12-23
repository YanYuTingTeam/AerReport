package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.ReportTrackingStore;
import com.aermini.report.models.ReportRecord;
import com.aermini.report.models.ReportTarget;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 数据库持有追踪状态。本服仅保留在线志愿者的心跳和代理订阅。 */
public final class ReportTrackingManager {
    private final AerReport plugin;
    private final ReportTrackingStore store;
    private final Map<UUID, Session> sessions = new HashMap<>();

    private static final class Session {
        final Player staff;
        final ReportRecord record;
        final String watch = UUID.randomUUID().toString();
        int lookup;
        long lastConnect;
        String destination;

        Session(Player staff, ReportRecord record) {
            this.staff = staff;
            this.record = record;
        }
    }

    public ReportTrackingManager(AerReport plugin) {
        this.plugin = plugin;
        this.store = plugin.getReportManager().getTrackingStore();
    }

    private interface Query<T> {
        T run() throws SQLException;
    }

    private static boolean allowed(Player player) {
        return player.isOnline() && player.hasPermission("aerreport.staff.main");
    }

    private <T> void query(Player player, Query<T> work, Consumer<T> callback, boolean notifyFailure) {
        plugin.getDatabaseManager().asyncRun(() -> {
            try {
                T result = work.run();
                if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                    if (allowed(player)) callback.accept(result);
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("更新举报追踪失败 -> " + e.getMessage());
                if (notifyFailure && plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                    if (player.isOnline()) player.sendMessage(plugin.getConfigManager().getMessage("gui.process-fail"));
                });
            }
        });
    }

    public void openDefault(Player player) {
        restore(player, true);
    }

    public void restore(Player player, boolean open) {
        if (!allowed(player)) return;
        UUID viewer = player.getUniqueId();
        BooleanSupplier current = open ? plugin.getGUIManager().getTargetResolver().beginRequest(viewer) : () -> false;
        query(player, () -> {
            ReportRecord record = store.current(viewer.toString());
            if (record != null && !store.renew(record.getId(), viewer.toString())) return null;
            return record;
        }, record -> {
            bind(player, record);
            if (!current.getAsBoolean()) return;
            if (record == null) plugin.getGUIManager().openPanelGUI(player, 1);
            else plugin.getGUIManager().openTrackedGUI(player, record, record.isAutoFollow());
        }, open);
    }

    public void select(Player player, ReportRecord cached, boolean track) {
        if (!allowed(player) || cached == null) return;
        UUID viewer = player.getUniqueId();
        String staff = viewer.toString();
        String name = player.getName();
        BooleanSupplier current = plugin.getGUIManager().getTargetResolver().beginRequest(viewer);
        long requestedAt = System.currentTimeMillis();
        query(player, () -> track ? store.start(cached, staff, name, requestedAt) : plugin.getReportManager().getReport(cached.getId()),
                record -> {
                    boolean own = record != null && record.isProcessing() && staff.equals(record.getProcessingBy());
                    if (own) bind(player, record);
                    if (!current.getAsBoolean()) return;
                    if (own) {
                        plugin.getGUIManager().openTrackedGUI(player, record, record.isAutoFollow());
                    } else if (!track && record != null && record.isPending()) {
                        plugin.getGUIManager().openAdminGUINow(player, record);
                    } else {
                        player.sendMessage(plugin.getConfigManager().getMessage("gui.report-already-processed"));
                        openDefault(player);
                    }
                }, true);
    }

    public void release(Player player, ReportRecord record) {
        UUID viewer = player.getUniqueId();
        String staff = viewer.toString();
        BooleanSupplier current = plugin.getGUIManager().getTargetResolver().beginRequest(viewer);
        invalidateMove(player, record);
        player.closeInventory();
        query(player, () -> store.release(record.getId(), staff), released -> {
            if (released) complete(player, record);
            player.sendMessage(plugin.getConfigManager().getMessage(
                    released ? "gui.track-released" : "gui.report-already-processed"));
            if (current.getAsBoolean()) openDefault(player);
        }, true);
    }

    public void toggle(Player player, ReportRecord record, boolean enabled, Inventory menu) {
        if (enabled && !plugin.isPatrolling(player.getUniqueId())) {
            player.sendMessage(plugin.getConfigManager().getMessage("gui.need-patrol"));
            return;
        }
        String staff = player.getUniqueId().toString();
        if (!enabled) invalidateMove(player, record);
        query(player, () -> store.setAutoFollow(record.getId(), staff, enabled) ? store.current(staff) : null,
                updated -> {
                    if (updated == null) {
                        complete(player, record);
                        player.sendMessage(plugin.getConfigManager().getMessage("gui.report-already-processed"));
                        if (plugin.getGUIManager().isTrackedMenu(player, menu)) player.closeInventory();
                        return;
                    }
                    bind(player, updated);
                    if (plugin.getGUIManager().isTrackedMenu(player, menu)) {
                        plugin.getGUIManager().openTrackedGUI(player, updated, updated.isAutoFollow());
                    }
                }, true);
    }

    private void bind(Player player, ReportRecord record) {
        UUID id = player.getUniqueId();
        Session old = sessions.get(id);
        if (old != null && old.staff == player && record != null && old.record.getId() == record.getId()
                && old.record.isAutoFollow() == record.isAutoFollow()) return;
        if (old != null) forget(old.staff);
        if (record == null) return;
        Session session = new Session(player, record);
        sessions.put(id, session);
        if (record.isAutoFollow()) {
            subscribe(session);
            locate(session);
        }
    }

    private Session matching(Player player, ReportRecord record) {
        Session session = sessions.get(player.getUniqueId());
        return session != null && session.staff == player
                && session.record.getReportedUuid().equals(record.getReportedUuid())
                && session.record.getReportType().equals(record.getReportType()) ? session : null;
    }

    // 点击取消或处罚时，之前已经排入主线程的跟服回调也不能再发出 Connect。
    public void invalidateMove(Player player, ReportRecord record) {
        Session session = matching(player, record);
        if (session != null) session.lookup++;
    }

    public void complete(Player player, ReportRecord record) {
        if (matching(player, record) != null) forget(player);
    }

    // 子服退出也会触发 Quit，不能在这里把共享工单退回队列。
    public void forget(Player player) {
        Session session = sessions.get(player.getUniqueId());
        if (session == null || session.staff != player) return;
        sessions.remove(player.getUniqueId());
        if (session.record.isAutoFollow() && player.isOnline()) {
            plugin.getPlayerDataManager().watchTarget(player, session.watch, null);
        }
    }

    /** 载体可以是任意在线玩家。事务提交后才向代理回执，失败时由代理补发。 */
    public void disconnect(UUID player, long at, Runnable acknowledge) {
        plugin.getDatabaseManager().asyncRun(() -> {
            try {
                store.disconnect(player, at);
                if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, acknowledge);
            } catch (SQLException e) {
                plugin.getLogger().warning("处理代理离线举报失败 -> " + player + ": " + e.getMessage());
            }
        });
    }

    public Map<UUID, ReportRecord> trackedReports() {
        Map<UUID, ReportRecord> snapshot = new HashMap<>();
        sessions.forEach((id, session) -> snapshot.put(id, session.record));
        return snapshot;
    }

    public void discardEnded(Map<UUID, ReportRecord> snapshot, Map<Integer, String> states) {
        snapshot.forEach((id, record) -> {
            Session session = sessions.get(id);
            if (session == null || session.record != record) return;
            String status = states.get(record.getId());
            // processed 可能只是正在等待处罚执行，不在这里打断。
            if ("fake".equals(status) || "pending".equals(status)) forget(session.staff);
        });
    }

    private void subscribe(Session session) {
        plugin.getPlayerDataManager().watchTarget(session.staff, session.watch, session.record.getReportedUuid());
    }

    public void heartbeat() {
        plugin.getDatabaseManager().asyncRun(() -> {
            try {
                store.expire();
            } catch (SQLException e) {
                plugin.getLogger().warning("回收过期追踪失败 -> " + e.getMessage());
            }
        });
        for (Session session : new ArrayList<>(sessions.values())) {
            Player staff = session.staff;
            UUID id = staff.getUniqueId();
            if (!allowed(staff)) {
                forget(staff);
                continue;
            }
            query(staff, () -> store.renew(session.record.getId(), id.toString()), renewed -> {
                if (sessions.get(id) != session) return;
                if (!renewed) forget(staff);
                else if (session.record.isAutoFollow()) subscribe(session);
            }, false);
        }
    }

    // 跨代理或推送丢失时也能跟上。仅自动跟服的追踪会查询位置。
    public void poll() {
        for (Session session : sessions.values()) {
            if (session.record.isAutoFollow()) locate(session);
        }
    }

    public void targetLeft(UUID id) {
        // 代理的切服事件可能先于原子服的 Quit。等旧 Player 从本服移除后再核对一次，
        // 也覆盖志愿者与目标从不同代理进入同一子服的情况。
        for (Session session : sessions.values()) {
            if (session.record.getReportedUuid().equalsIgnoreCase(id.toString()) && watching(session)) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> locate(session), 2L);
            }
        }
    }

    public void moved(Player carrier, String watch, String target) {
        Session session = sessions.get(carrier.getUniqueId());
        if (session != null && carrier == session.staff && session.watch.equals(watch)
                && session.record.getReportedUuid().equalsIgnoreCase(target)) locate(session);
    }

    private boolean watching(Session session) {
        Player staff = session.staff;
        return sessions.get(staff.getUniqueId()) == session && session.record.isAutoFollow()
                && allowed(staff) && plugin.isPatrolling(staff.getUniqueId());
    }

    // 推送只触发重新定位，不使用消息内的服名作为传送指令。连续转服只采纳最后一次查询。
    private void locate(Session session) {
        if (!watching(session)) return;
        int request = ++session.lookup;
        Player staff = session.staff;
        String staffId = staff.getUniqueId().toString();
        plugin.getPlayerDataManager().resolveOnlinePlayer(staff, session.record.getReportedName(), target -> {
            // 快速重连时，代理可能正在补发上次断线。旧工单不能把志愿者拉到目标服。
            if (target == null || target.isDisconnectPending() || request != session.lookup || !watching(session)
                    || !session.record.getReportedUuid().equalsIgnoreCase(target.getUuid().toString())
                    || !differentServer(target)) return;
            query(staff, () -> {
                ReportRecord active = store.current(staffId);
                return active != null && active.getId() == session.record.getId() && active.isAutoFollow()
                        && !plugin.getDatabaseManager().isRemotePatrolHidden(target.getUuid());
            }, valid -> {
                if (!valid || request != session.lookup || !watching(session) || !differentServer(target)) return;
                String server = target.getServer();
                long now = System.currentTimeMillis();
                if (server.equals(session.destination) && now - session.lastConnect < 5000L) return;
                session.destination = server;
                session.lastConnect = now;
                plugin.getBungeeManager().sendToServer(staff, server);
            }, false);
        });
    }

    private boolean differentServer(ReportTarget target) {
        String local = plugin.getServerName();
        return local != null && !"unknown".equalsIgnoreCase(local) && !target.getServer().equalsIgnoreCase(local)
                && Bukkit.getPlayer(target.getUuid()) == null;
    }
}
