package com.aermini.report.events;

import com.aermini.report.models.ReportRecord;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/** 志愿者取得处理权后、播报和执行任何处罚动作前触发一次。取消会回滚本次抢占。 */
public final class ReportPunishEvent extends ReportStaffEvent implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Player player;
    private final String reportedName;
    private final String reasonId;
    private final String reasonName;
    private final boolean ban;
    private final boolean direct;
    private boolean cancelled;

    public ReportPunishEvent(Player player, ReportRecord record, String reasonId, String reasonName, boolean ban) {
        super(record.getId(), UUID.fromString(record.getReportedUuid()), record.getReportType(), player.getUniqueId());
        this.player = player;
        this.reportedName = record.getReportedName();
        this.reasonId = reasonId;
        this.reasonName = reasonName;
        this.ban = ban;
        this.direct = record.getDirectTarget() != null;
    }

    /** 正在操作的志愿者。 */
    public Player getPlayer() { return player; }
    public String getReportedName() { return reportedName; }
    public String getReasonId() { return reasonId; }
    public String getReasonName() { return reasonName; }
    public boolean isBan() { return ban; }
    /** 从 /vtn 发起，包括复用已有工单的情况。 */
    public boolean isDirect() { return direct; }

    @Override
    public boolean isCancelled() { return cancelled; }

    @Override
    public void setCancelled(boolean cancelled) { this.cancelled = cancelled; }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
