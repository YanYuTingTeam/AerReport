package com.aermini.report.events;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/** 本服巡查身份和 aerreport:patrol 标记生效后同步触发一次。游戏模式和跨服存储可能仍在同步。 */
public final class PatrolStartEvent extends PlayerEvent {
    public enum Cause {
        /** 志愿者主动开启巡查。 */
        MANUAL,
        /** 进入子服或插件启用时恢复已保存的巡查身份。 */
        RESTORE
    }

    private static final HandlerList HANDLERS = new HandlerList();
    private final Cause cause;

    public PatrolStartEvent(Player player, Cause cause) {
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
