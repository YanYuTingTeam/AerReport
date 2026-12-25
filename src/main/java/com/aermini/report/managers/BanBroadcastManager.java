package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.database.BanNoticeStore;
import com.aermini.report.database.BanNoticeStore.Notice;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.events.BanBroadcastEvent;
import com.aermini.report.events.BanBroadcastEvent.Source;
import com.aermini.report.models.ReportRecord;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 处罚和独立公告共用目标核对、房间选择与跨服回执。只有处罚流程持有举报处理权。 */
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

    /** 外部插件可在踢出玩家前由控制台调用。本服立即发送，不创建举报或执行命令。 */
    public void notifyBan(String name, Consumer<String> done) {
        if (!plugin.getConfigManager().isBanBroadcastEnabled()) {
            done.accept("disabled");
            return;
        }
        Player local = Bukkit.getPlayerExact(name);
        if (local != null && local.isOnline()) {
            done.accept(announce(local, name, Source.NOTIFY, null) ? "sent" : "failed");
            return;
        }
        if (!db.isAvailable()) {
            done.accept("failed");
            return;
        }
        long issuedAt = System.currentTimeMillis();
        Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        if (carrier == null) {
            queueNotification(name, null, issuedAt, done);
            return;
        }
        plugin.getPlayerDataManager().resolveOnlinePlayer(carrier, name, target -> {
            if (target == null) done.accept("failed");
            else queueNotification(target.getName(), target.getUuid(), issuedAt, done);
        });
    }

    private void queueNotification(String name, UUID target, long issuedAt, Consumer<String> done) {
        db.asyncRun(() -> {
            try {
                String token = store.enqueueNotify(name, target, issuedAt);
                if (token == null) {
                    main(() -> done.accept("failed"));
                    return;
                }
                main(() -> awaitReceipt(token, issuedAt + BanNoticeStore.TTL_MS, () -> true, state ->
                        done.accept("sent".equals(state) || "disabled".equals(state) ? state : "failed")));
            } catch (SQLException e) {
                warn(e);
                main(() -> done.accept("failed"));
            }
        });
    }

    public void beforeBan(Player staff, ReportRecord record, Consumer<Boolean> done) {
        UUID id = UUID.fromString(record.getReportedUuid());
        Player target = Bukkit.getPlayer(id);
        if (target != null && target.isOnline()) {
            done.accept(announce(target, record.getReportedName(), Source.PUNISHMENT, record.getId()));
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
                main(() -> awaitReceipt(token, deadline, () -> plugin.getGUIManager().canManage(staff, record), state -> {
                    if ("waiting".equals(state) && record.getDirectTarget() == null) {
                        // 仅历史工单允许在代理确认离线后继续处罚。
                        plugin.getPlayerDataManager().confirmOffline(staff, record.getReportedName(), offline ->
                                done.accept(offline && Bukkit.getPlayer(id) == null));
                    } else {
                        done.accept("sent".equals(state));
                    }
                }));
            } catch (SQLException e) {
                warn(e);
                main(() -> done.accept(false));
            }
        });
    }

    private boolean announce(Player player, String expectedName, Source source, Integer reportId) {
        if (!expectedName.equalsIgnoreCase(player.getName())) return false;
        // 目标服即使关闭播报，也要在核验身份后给发起服成功回执。
        if (!plugin.getConfigManager().isBanBroadcastEnabled()) return true;
        String template = plugin.getConfigManager().getMessage("broadcast.ban");
        if (template == null || template.isEmpty()) return false;
        BanBroadcastEvent event = new BanBroadcastEvent(player, source, reportId,
                template.replace("%player%", player.getName()));
        plugin.getServer().getPluginManager().callEvent(event);
        return audience.broadcast(player, event.getMessage());
    }

    private void awaitReceipt(String token, long deadline, BooleanSupplier allowed, Consumer<String> done) {
        boolean authorized = allowed.getAsBoolean();
        db.asyncRun(() -> {
            try {
                String state = store.state(token);
                boolean expired = System.currentTimeMillis() >= deadline;
                if (authorized && !expired && ("waiting".equals(state) || "sending".equals(state))) {
                    if (plugin.isEnabled()) Bukkit.getScheduler().runTaskLater(plugin,
                            () -> awaitReceipt(token, deadline, allowed, done), 4L);
                    return;
                }
                store.remove(token);
                main(() -> done.accept(authorized ? state : "failed"));
            } catch (SQLException e) {
                warn(e);
                main(() -> done.accept("failed"));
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
                        UUID id;
                        try {
                            id = UUID.fromString(notice.target);
                        } catch (IllegalArgumentException malformed) {
                            continue; // 个别旧玩家记录缺少有效 UUID 时，其他公告仍应送达。
                        }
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
                    boolean disabled = !moved && notice.standalone && notice.name.equalsIgnoreCase(target.getName())
                            && !plugin.getConfigManager().isBanBroadcastEnabled();
                    boolean sent = !moved && !disabled && announce(target, notice.name,
                            notice.standalone ? Source.NOTIFY : Source.PUNISHMENT, notice.reportId);
                    db.asyncRun(() -> {
                        try {
                            if (moved) store.retry(notice.id);
                            else if (disabled) store.skip(notice.id);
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
