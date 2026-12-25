package com.aermini.report.events;

import org.bukkit.event.HandlerList;

import java.util.UUID;

/** 处罚或判假提交后每组合并举报触发一次。getReportId() 为结案主记录。 */
public final class ReportResolveEvent extends ReportStaffEvent {
    private static final HandlerList HANDLERS = new HandlerList();

    public enum Result {
        PUNISHED, FAKE, OFFLINE_FAKE
    }

    private final Result result;
    private final int reportCount;
    private final String staffName;
    private final String reasonId;
    private final String reasonName;
    private final String banId;

    public ReportResolveEvent(int reportId, UUID reportedUuid, String reportType, UUID staffUuid,
                              String staffName, Result result, int reportCount, String reasonId,
                              String reasonName, String banId) {
        super(reportId, reportedUuid, reportType, staffUuid);
        this.staffName = staffName;
        this.result = result;
        this.reportCount = reportCount;
        this.reasonId = reasonId;
        this.reasonName = reasonName;
        this.banId = banId;
    }

    public Result getResult() { return result; }
    /** 本次实际结案的记录数，含主记录。 */
    public int getReportCount() { return reportCount; }
    public String getStaffName() { return staffName; }
    public String getReasonId() { return reasonId; }
    public String getReasonName() { return reasonName; }
    /** 未取得关联的 LiteBans 编号时为 null。 */
    public String getBanId() { return banId; }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
