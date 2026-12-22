package com.aermini.report.models;

import org.bukkit.Location;

import java.util.UUID;

/** 主线程采集的举报现场。异步保存时无需再访问玩家、位置或世界对象。 */
public final class ReportSubmission {
    private final UUID reporterUuid;
    private final String reporterName;
    private final ReportTarget target;
    private final long reportTime;
    private final Position reporterPosition;
    private final Position reportedPosition;

    public ReportSubmission(UUID reporterUuid, String reporterName, ReportTarget target,
                            Location reporterLocation, Location reportedLocation) {
        this.reporterUuid = reporterUuid;
        this.reporterName = reporterName;
        this.target = target;
        this.reportTime = System.currentTimeMillis();
        this.reporterPosition = new Position(reporterLocation);
        this.reportedPosition = new Position(reportedLocation);
    }

    public UUID getReporterUuid() { return reporterUuid; }
    public String getReporterName() { return reporterName; }
    public ReportTarget getTarget() { return target; }
    public long getReportTime() { return reportTime; }
    public Position getReporterPosition() { return reporterPosition; }
    public Position getReportedPosition() { return reportedPosition; }

    public static final class Position {
        private final double x, y, z;
        private final String world;

        private Position(Location location) {
            x = location == null ? 0 : location.getX();
            y = location == null ? 0 : location.getY();
            z = location == null ? 0 : location.getZ();
            world = location == null || location.getWorld() == null ? null : location.getWorld().getName();
        }

        public double getX() { return x; }
        public double getY() { return y; }
        public double getZ() { return z; }
        public String getWorld() { return world; }
    }
}
