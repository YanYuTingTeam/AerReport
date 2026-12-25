package com.aermini.report.events;

import org.bukkit.event.HandlerList;

import java.util.UUID;

/** 自动跟服状态改变后触发。结束追踪时如已启用跟服，会先触发关闭事件。 */
public final class AutoFollowToggleEvent extends ReportStaffEvent {
    private static final HandlerList HANDLERS = new HandlerList();
    private final boolean enabled;

    public AutoFollowToggleEvent(int reportId, UUID reportedUuid, String reportType, UUID staffUuid, boolean enabled) {
        super(reportId, reportedUuid, reportType, staffUuid);
        this.enabled = enabled;
    }

    public boolean isEnabled() { return enabled; }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
