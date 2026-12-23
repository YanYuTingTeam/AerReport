package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.BanNoticeStore;
import com.aermini.report.database.BanNoticeStore.Notice;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.models.ReportRecord;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** 在抢占举报并核对身份后调用。发起服启用播报时，在线目标所在服须确认已播报或按配置跳过。 */
public final class BanBroadcastManager {
    private final AerReport plugin;
    private final DatabaseManager db;
    private final BanNoticeStore store;
    private final BanAudience audience;
    private boolean polling;

    public BanBroadcastManager(AerReport plugin) {
        this(plugin, new BanNoticeStore(plugin.getDatabaseManager()), new BanAudience(plugin));
    }

    BanBroadcastManager(AerReport plugin, BanNoticeStore store, BanAudience audience) {
        this.plugin = plugin;
        this.db = plugin.getDatabaseManager();
        this.store = store;
        this.audience = audience;
    }

    public void beforeBan(Player staff, ReportRecord record, Consumer<Boolean> done) {
        UUID id = UUID.fromString(record.getReportedUuid());
        Player target = Bukkit.getPlayer(id);
        if (target != null && target.isOnline()) {
            done.accept(announce(target, record.getReportedName()));
            return;
        }
        if (!plugin.getConfigManager().isBanBroadcastEnabled()) {
            done.accept(true);
            return;
        }
        // 不能用举报时的服务器推断当前房间。由持有该 UUID 在线连接的子服领取。
        String owner = staff.getUniqueId().toString();
        db.asyncRun(() -> {
            try {
                String token = store.enqueue(record.getId(), owner, id.toString(), record.getReportedName());
                if (token == null) {
                    main(() -> done.accept(false));
                    return;
                }
                long deadline = System.currentTimeMillis() + BanNoticeStore.TTL_MS;
                main(() -> awaitReceipt(staff, record, token, deadline, done));
            } catch (SQLException e) {
                warn(e);
                main(() -> done.accept(false));
            }
        });
    }

    private boolean announce(Player player, String expectedName) {
        if (!expectedName.equalsIgnoreCase(player.getName())) return false;
        // 目标服即使关闭播报，也要在核验身份后给发起服成功回执。
        if (!plugin.getConfigManager().isBanBroadcastEnabled()) return true;
        String template = plugin.getConfigManager().getMessage("broadcast.ban");
        return audience.broadcast(player, template.replace("%player%", player.getName()));
    }

    private void awaitReceipt(Player staff, ReportRecord record, String token, long deadline, Consumer<Boolean> done) {
        boolean authorized = plugin.getGUIManager().canManage(staff, record);
        db.asyncRun(() -> {
            try {
                String state = store.state(token);
                boolean expired = System.currentTimeMillis() >= deadline;
                if (authorized && !expired && ("waiting".equals(state) || "sending".equals(state))) {
                    if (plugin.isEnabled()) Bukkit.getScheduler().runTaskLater(plugin,
                            () -> awaitReceipt(staff, record, token, deadline, done), 4L);
                    return;
                }
                store.remove(token);
                main(() -> {
                    if (authorized && "waiting".equals(state) && record.getDirectTarget() == null) {
                        // /vt 允许处理离线历史工单。无人领取时再核对一次，在线目标不能跳过播报。
                        plugin.getPlayerDataManager().confirmOffline(staff, record.getReportedName(), offline ->
                                done.accept(offline && Bukkit.getPlayer(UUID.fromString(record.getReportedUuid())) == null));
                    } else {
                        done.accept(authorized && "sent".equals(state));
                    }
                });
            } catch (SQLException e) {
                warn(e);
                main(() -> done.accept(false));
            }
        });
    }

    /** 每个有玩家的子服每秒批量检查一次，无需代理转发或额外的 Redis 通道。 */
    public void poll() {
        if (polling || Bukkit.getOnlinePlayers().isEmpty() || !db.isAvailable()) return;
        polling = true;
        db.asyncRun(() -> {
            try {
                List<Notice> notices = store.pending();
                main(() -> {
                    polling = false;
                    for (Notice notice : notices) {
                        UUID id = UUID.fromString(notice.target);
                        Player player = Bukkit.getPlayer(id);
                        if (player != null && player.isOnline()) take(notice, id);
                    }
                });
            } catch (SQLException e) {
                warn(e);
                main(() -> polling = false);
            }
        });
    }

    private void take(Notice notice, UUID id) {
        db.asyncRun(() -> {
            try {
                if (!store.take(notice.id)) return;
                main(() -> {
                    if (System.currentTimeMillis() >= notice.expiresAt) return;
                    Player target = Bukkit.getPlayer(id);
                    boolean moved = target == null || !target.isOnline();
                    boolean sent = !moved && announce(target, notice.name);
                    db.asyncRun(() -> {
                        try {
                            if (moved) store.retry(notice.id);
                            else store.finish(notice.id, sent);
                        } catch (SQLException e) {
                            warn(e);
                        }
                    });
                });
            } catch (SQLException e) {
                warn(e);
            }
        });
    }

    public void cleanup() {
        try {
            store.cleanExpired();
        } catch (SQLException e) {
            warn(e);
        }
    }

    private void main(Runnable task) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, task);
    }

    private void warn(SQLException e) {
        plugin.getLogger().warning("跨服封禁播报失败 -> " + e.getMessage());
    }
}
