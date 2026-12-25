package com.aermini.report.events;

import com.aermini.report.models.ReportSubmission;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/** 玩家举报入库后在提交服触发。直接处罚和关窗审计不触发。 */
public final class ReportSubmitEvent extends ReportEvent {
    private static final HandlerList HANDLERS = new HandlerList();
    private final ReportSubmission submission;
    private final String reasonId;
    private final String reasonName;

    public ReportSubmitEvent(int reportId, ReportSubmission submission, String reportType,
                             String reasonId, String reasonName) {
        super(reportId, submission.getTarget().getUuid(), reportType);
        this.submission = submission;
        this.reasonId = reasonId;
        this.reasonName = reasonName;
    }

    public UUID getReporterUuid() { return submission.getReporterUuid(); }
    public String getReporterName() { return submission.getReporterName(); }
    public String getReportedName() { return submission.getTarget().getName(); }
    public String getServer() { return submission.getTarget().getServer(); }
    public long getReportTime() { return submission.getReportTime(); }
    public String getReasonId() { return reasonId; }
    public String getReasonName() { return reasonName; }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
