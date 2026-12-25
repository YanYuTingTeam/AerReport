package com.aermini.report.events;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

import java.util.UUID;

/** 巡查者手动传送成功后在落地子服同步触发。切换子服或自动跟服本身不触发。 */
public final class PatrolTeleportEvent extends PlayerEvent {
    public enum Cause {
        /** 目标玩家的实时位置。 */
        CURRENT,
        /** 提交举报时记录的位置。 */
        REPORT_TIME
    }

    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID targetUuid;
    private final Cause cause;
    private final Location destination;

    public PatrolTeleportEvent(Player player, UUID targetUuid, Cause cause) {
        super(player);
        this.targetUuid = targetUuid;
        this.cause = cause;
        this.destination = player.getLocation().clone();
    }

    /** 传送目标可能是举报人或被举报人，使用历史位置时该玩家可以不在线。 */
    public UUID getTargetUuid() {
        return targetUuid;
    }

    public Cause getCause() {
        return cause;
    }

    /** 传送完成时巡查者实际落点的副本，包含其他插件对传送位置的调整。 */
    public Location getDestination() {
        return destination.clone();
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
