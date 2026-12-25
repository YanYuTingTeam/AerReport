package com.aermini.report.events;

import java.util.UUID;

/** 追踪和处理举报时的身份快照，志愿者不一定在事件发生的子服在线。 */
public abstract class ReportStaffEvent extends ReportEvent {
    private final UUID staffUuid;

    protected ReportStaffEvent(int reportId, UUID reportedUuid, String reportType, UUID staffUuid) {
        super(reportId, reportedUuid, reportType);
        this.staffUuid = staffUuid;
    }

    /** 系统自动判假时为 null。 */
    public UUID getStaffUuid() { return staffUuid; }
}
