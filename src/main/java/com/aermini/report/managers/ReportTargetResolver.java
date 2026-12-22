package com.aermini.report.managers;

import com.aermini.report.AerReport;
import com.aermini.report.models.ReportTarget;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 在主线程解析命令目标。打开菜单后再查时必须仍为同一 UUID。 */
public final class ReportTargetResolver {
    private final AerReport plugin;
    private final Map<UUID, Object> pending = new HashMap<>();

    public ReportTargetResolver(AerReport plugin) {
        this.plugin = plugin;
    }

    public static boolean canPunish(Player player) {
        return player.hasPermission("aerreport.staff") || player.hasPermission("aerreport.staff.main");
    }

    public void cancel(UUID viewerId) {
        pending.remove(viewerId);
    }

    // 查完在线状态还可能要异步读工单。只有最后一次菜单请求可以开窗。
    public BooleanSupplier beginRequest(UUID viewerId) {
        Object request = new Object();
        pending.put(viewerId, request);
        return () -> pending.remove(viewerId, request);
    }

    public void resolve(Player viewer, String name, UUID expectedId, boolean direct,
                        Consumer<ReportTarget> found) {
        BooleanSupplier current = beginRequest(viewer.getUniqueId());
        lookup(viewer, name, expectedId, direct, target -> {
            if (!current.getAsBoolean() || !viewer.isOnline()) return;
            if (target == null) offline(viewer);
            else found.accept(target);
        });
    }

    // 已抢占的工单必须收到结果以便失败时释放，不能被之后的菜单请求静默取消。
    public void verifyDirect(Player viewer, ReportTarget selected, Consumer<ReportTarget> result) {
        lookup(viewer, selected.getName(), selected.getUuid(), true, result);
    }

    private void lookup(Player viewer, String name, UUID expectedId, boolean direct,
                        Consumer<ReportTarget> result) {
        if (!viewer.isOnline() || (direct && !canPunish(viewer))) {
            result.accept(null);
            return;
        }
        Player local = Bukkit.getPlayerExact(name);
        // 本服隐藏玩家不能再通过代理查询绕过 canSee 和巡查检查。
        if (local != null) {
            result.accept(resolveLocal(viewer, local, expectedId));
            return;
        }
        if (!viewer.hasPermission("aerreport.staff")) {
            result.accept(null);
            return;
        }
        plugin.getPlayerDataManager().resolveOnlinePlayer(viewer, name, target -> {
            if (target == null || !viewer.isOnline() || (expectedId != null && !expectedId.equals(target.getUuid()))) {
                result.accept(null);
                return;
            }
            plugin.getDatabaseManager().asyncRun(() -> {
                boolean hidden = plugin.getDatabaseManager().isRemotePatrolHidden(target.getUuid());
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!viewer.isOnline() || !viewer.hasPermission("aerreport.staff") || hidden) {
                        result.accept(null);
                        return;
                    }
                    Player nowLocal = Bukkit.getPlayerExact(target.getName());
                    if (nowLocal != null) {
                        result.accept(resolveLocal(viewer, nowLocal, target.getUuid()));
                    } else if (target.getServer().equalsIgnoreCase(plugin.getServerName())
                            || Bukkit.getPlayer(target.getUuid()) != null) {
                        result.accept(null);
                    } else {
                        result.accept(target);
                    }
                });
            });
        });
    }

    private ReportTarget resolveLocal(Player viewer, Player local, UUID expectedId) {
        if ((expectedId != null && !expectedId.equals(local.getUniqueId()))
                || !plugin.getReportManager().isReportTargetVisible(viewer, local)) return null;
        return new ReportTarget(local.getUniqueId(), local.getName(), plugin.getServerName());
    }

    private void offline(Player viewer) {
        viewer.sendMessage(plugin.getConfigManager().getMessage("player_offline"));
    }
}
