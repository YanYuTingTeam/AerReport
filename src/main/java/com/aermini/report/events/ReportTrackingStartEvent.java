package com.aermini.report.events;

import org.bukkit.event.HandlerList;

import java.util.UUID;

/** 领取一组举报成功后触发。续期和转服恢复不会重复触发。 */
public final class ReportTrackingStartEvent extends ReportStaffEvent {
    private static final HandlerList HANDLERS = new HandlerList();

    public ReportTrackingStartEvent(int reportId, UUID reportedUuid, String reportType, UUID staffUuid) {
        super(reportId, reportedUuid, reportType, staffUuid);
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
