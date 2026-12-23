package com.aermini.report.managers;

import com.aermini.report.AerReport;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** 在目标所在子服的主线程上，按封禁前的实际房间选择接收者。 */
public final class BanAudience {
    private final AerReport plugin;

    public BanAudience(AerReport plugin) {
        this.plugin = plugin;
    }

    public boolean broadcast(Player target, String message) {
        if (target == null || !target.isOnline() || message == null || message.isEmpty()) return false;
        try {
            // 先完整确定范围，避免查询中途异常导致部分发送或误播到其他房间。
            List<Player> recipients = recipients(target);
            if (recipients.isEmpty()) return false;
            String[] lines = message.split("\\r\\n|\\r|\\n", -1);
            for (Player player : recipients) {
                for (String line : lines) player.sendMessage(line);
            }
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            plugin.getLogger().warning("发送封禁公告失败，未扩大广播范围。原因：" + e);
            return false;
        }
    }

    private List<Player> recipients(Player target) throws ReflectiveOperationException {
        Plugin bedwars = Bukkit.getPluginManager().getPlugin("BedwarsRel");
        Object manager = null;
        Method getGame = null;
        Object room = null;
        if (bedwars != null && bedwars.isEnabled()) {
            Method getManager = bedwars.getClass().getMethod("getGameManager");
            manager = getManager.invoke(bedwars);
            if (manager == null) throw new IllegalStateException("BedwarsRel 对局管理器不可用");
            getGame = getManager.getReturnType().getMethod("getGameOfPlayer", Player.class);
            room = getGame.invoke(manager, target);
        }
        List<Player> recipients = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            // GameManager 在转旁观后仍保留房间归属，直至玩家离开房间。
            if (player.isOnline() && (room == null || getGame.invoke(manager, player) == room)) {
                recipients.add(player);
            }
        }
        return recipients;
    }
}
