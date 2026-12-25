package com.aermini.report.events;

import org.bukkit.event.HandlerList;

import java.util.UUID;

/** 追踪关系解除后触发。getStaffUuid() 为原追踪者。 */
public final class ReportTrackingEndEvent extends ReportStaffEvent {
    private static final HandlerList HANDLERS = new HandlerList();

    public enum Cause {
        RELEASED, EXPIRED, DISCONNECTED, RESOLVED, RESET
    }

    private final Cause cause;

    public ReportTrackingEndEvent(int reportId, UUID reportedUuid, String reportType, UUID staffUuid, Cause cause) {
        super(reportId, reportedUuid, reportType, staffUuid);
        this.cause = cause;
    }

    public Cause getCause() { return cause; }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
