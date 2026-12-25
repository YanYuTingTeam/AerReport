package com.aermini.report.events;

import org.bukkit.event.Event;

import java.util.UUID;

/** 举报事件的只读公共信息。请监听具体的事件类。 */
public abstract class ReportEvent extends Event {
    private final int reportId;
    private final UUID reportedUuid;
    private final String reportType;

    protected ReportEvent(int reportId, UUID reportedUuid, String reportType) {
        this.reportId = reportId;
        this.reportedUuid = reportedUuid;
        this.reportType = reportType;
    }

    public int getReportId() { return reportId; }
    public UUID getReportedUuid() { return reportedUuid; }
    public String getReportType() { return reportType; }
}
