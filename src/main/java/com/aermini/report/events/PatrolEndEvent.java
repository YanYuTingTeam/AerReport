package com.aermini.report.events;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/** 本服巡查身份和 aerreport:patrol 标记清除后同步触发一次。仅 MANUAL 表示主动关闭巡查。 */
public final class PatrolEndEvent extends PlayerEvent {
    public enum Cause {
        /** 主动关闭巡查，包括从观察模式退出。 */
        MANUAL,
        /** 离开本子服，包括正常切服。保留跨服巡查状态。 */
        QUIT,
        /** 入服时已标记巡查，但复核发现权限不足或巡查已关闭。 */
        RESTORE_REJECTED,
        /** 插件停用，清理本服状态。 */
        PLUGIN_DISABLE
    }

    private static final HandlerList HANDLERS = new HandlerList();
    private final Cause cause;

    public PatrolEndEvent(Player player, Cause cause) {
        super(player);
        this.cause = cause;
    }

    public Cause getCause() {
        return cause;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
