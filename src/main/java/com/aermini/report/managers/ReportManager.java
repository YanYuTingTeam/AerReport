package com.aermini.report.managers;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import com.aermini.report.AerReport;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.managers.ConfigManager.ReasonConfig;
import com.aermini.report.models.PlayerInfo;
import com.aermini.report.models.ReportRecord;
import com.aermini.report.models.ReportSubmission;
import com.aermini.report.models.ReportTarget;
import com.aermini.report.utils.RedisKeys;
import redis.clients.jedis.params.SetParams;

public class ReportManager {
    private static final String DIRECT_CLOSED = "vtn_closed";
    private static final String DIRECT_CLOSED_NAME = "关闭面板，未执行处罚";
    private static final String REPORT_COLUMNS =
            "(server, reporter, reporter_name, reported, reported_name, reason_id, reason_name, " +
            "report_type, report_time, server_x, server_y, server_z, server_world, " +
            "reported_x, reported_y, reported_z, reported_world, chat_messages, status";
    private static final String REPORT_VALUES = " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ";

    private final AerReport plugin;
    private final DatabaseManager db;
    private final BedwarsReportFilter bedwars;
    private final java.util.concurrent.ConcurrentHashMap<UUID, Long> cooldowns;
    private final java.util.concurrent.ConcurrentHashMap<UUID, Integer> playerPages; // vt页码
    private final java.util.concurrent.ConcurrentHashMap<UUID, Integer> staffPages; // vtn页码
    private final java.util.concurrent.ConcurrentHashMap<UUID, String> staffReportType; // 志愿者当前查看的举报类型 behaviour/chat
    private final java.util.concurrent.ConcurrentHashMap<UUID, ReportRecord> selectedReports;
    public ReportManager(AerReport plugin) {
        this.plugin = plugin;
        this.db = plugin.getDatabaseManager();
        this.bedwars = new BedwarsReportFilter(plugin);
        this.cooldowns = new java.util.concurrent.ConcurrentHashMap<>();
        this.playerPages = new java.util.concurrent.ConcurrentHashMap<>();
        this.staffPages = new java.util.concurrent.ConcurrentHashMap<>();
        this.staffReportType = new java.util.concurrent.ConcurrentHashMap<>();
        this.selectedReports = new java.util.concurrent.ConcurrentHashMap<>();
    }

    // 玩家进服时可能已标记巡查，但异步恢复巡查状态和 hidePlayer 还未完成。
    boolean isReportTargetVisible(Player viewer, Player target) {
        return target != null && target.isOnline()
                && !plugin.isPatrolling(target.getUniqueId())
                && !target.hasMetadata(VolunteerManager.PATROL_METADATA)
                && viewer.canSee(target);
    }

    public List<Player> getVisibleReportTargets(Player viewer) {
        List<Player> targets = new ArrayList<>();
        for (Player target : Bukkit.getOnlinePlayers()) {
            if (isReportTargetVisible(viewer, target)) targets.add(target);
        }
        return targets;
    }

    public List<Player> getReportMenuTargets(Player viewer) {
        return bedwars.filter(viewer, getVisibleReportTargets(viewer));
    }

    public Player findVisibleReportTarget(Player viewer, String name) {
        Player target = Bukkit.getPlayerExact(name);
        return isReportTargetVisible(viewer, target) ? target : null;
    }

    public boolean isInCooldown(UUID uuid) {
        if (!cooldowns.containsKey(uuid)) return false;
        long lastTime = cooldowns.get(uuid);
        long cooldown = plugin.getConfigManager().getCooldown();
        return System.currentTimeMillis() - lastTime < cooldown;
    }

    public boolean isInCooldownGlobal(UUID uuid) {
        if (isInCooldown(uuid)) return true;
        try {
            return Boolean.TRUE.equals(plugin.getRedisManager().call(j -> j.exists(RedisKeys.cool(uuid)), false));
        } catch (Exception e) {
            return false;
        }
    }

    public void setCooldown(UUID uuid) {
        cooldowns.put(uuid, System.currentTimeMillis());
        try {
            long cooldown = plugin.getConfigManager().getCooldown();
            if (cooldown <= 0) return;
            plugin.getRedisManager().run(j -> j.set(RedisKeys.cool(uuid), "1",
                    SetParams.setParams().px(cooldown)));
        } catch (Exception ignored) {
        }
    }

    public long getRemainingCooldown(UUID uuid) {
        if (!cooldowns.containsKey(uuid)) return 0;
        long lastTime = cooldowns.get(uuid);
        long cooldown = plugin.getConfigManager().getCooldown();
        long remaining = cooldown - (System.currentTimeMillis() - lastTime);
        return remaining > 0 ? remaining : 0;
    }

    /**
     * 获取未处理举报次数
     * @param reporterUuid 举报者UUID
     * @param reportedUuid 被举报者UUID
     * @return 未处理的举报次数
     */
    public int getPendingReportCountByReporter(String reporterUuid, String reportedUuid) {
        String sql = "SELECT COUNT(*) FROM " + db.getTablePrefix() + "reports " +
                "WHERE reporter = ? AND reported = ? AND status IN ('pending', 'processing')";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reporterUuid);
            stmt.setString(2, reportedUuid);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取数据失败 -> " + e.getMessage());
        }
        return 0;
    }

    public boolean canReport(String reporterUuid, String reportedUuid) {
        int maxRepeat = plugin.getConfigManager().getMaxRepeat();
        if (maxRepeat <= 0) return true; // 不限制举报
        int currentCount = getPendingReportCountByReporter(reporterUuid, reportedUuid);
        return currentCount < maxRepeat;
    }

    public ReportSubmission captureReport(Player reporter, ReportTarget target) {
        // 两组坐标共用记录中的目标子服，跨服时不能把举报人所在服的位置写进去。
        Location reporterLocation = null;
        Location reportedLocation = null;
        if (target.getServer().equals(plugin.getServerName())) {
            reporterLocation = reporter.getLocation();
            Player reported = Bukkit.getPlayer(target.getUuid());
            if (reported != null && reported.isOnline()) reportedLocation = reported.getLocation();
        }
        return new ReportSubmission(reporter.getUniqueId(), reporter.getName(), target,
                reporterLocation, reportedLocation);
    }

    public int createReport(ReportSubmission submission, String reasonId, String reasonName,
                            String reportType, String chatMessages) {
        ReportTarget target = submission.getTarget();
        ReportSubmission.Position reporter = submission.getReporterPosition();
        ReportSubmission.Position reported = submission.getReportedPosition();
        String sql = "INSERT INTO " + db.getTablePrefix() + "reports " + REPORT_COLUMNS + ")" +
                REPORT_VALUES + "'pending')";
        try {
            return db.insertAndGetId(sql, target.getServer(), submission.getReporterUuid().toString(),
                    submission.getReporterName(), target.getUuid().toString(), target.getName(),
                    reasonId, reasonName, reportType, submission.getReportTime(),
                    reporter.getX(), reporter.getY(), reporter.getZ(), reporter.getWorld(),
                    reported.getX(), reported.getY(), reported.getZ(), reported.getWorld(), chatMessages);
        } catch (SQLException e) {
            plugin.getLogger().severe("创建举报失败 -> " + e.getMessage());
            e.printStackTrace();
            return -1;
        }
    }

    /** 关闭 /vtn 只记录本次未处罚的操作，不抢占、合并或处理玩家提交的举报。 */
    public void closeDirectReport(ReportRecord record, String staffUuid, String staffName) {
        if (record.getDirectTarget() == null || !"volunteer".equals(record.getReasonId())
                || !"other".equals(record.getReportType())) return;
        long closedAt = System.currentTimeMillis();
        db.asyncRun(() -> {
            String table = db.getTablePrefix() + "reports";
            int id = record.getId();
            try {
                if (id == 0) {
                    // 预览还没有数据库记录，直接写入最终状态，不产生中间的 pending。
                    String sql = "INSERT INTO " + table + " " + REPORT_COLUMNS +
                            ", processed_by, processed_by_name, processed_time, processed_reason_id, processed_reason_name)" +
                            REPORT_VALUES + "'processed', ?, ?, ?, ?, ?)";
                    id = db.insertAndGetId(sql, record.getServer(), record.getReporterUuid(), record.getReporterName(),
                            record.getReportedUuid(), record.getReportedName(), record.getReasonId(), record.getReasonName(),
                            record.getReportType(), record.getReportTime(), record.getServerX(), record.getServerY(),
                            record.getServerZ(), record.getServerWorld(), record.getReportedX(), record.getReportedY(),
                            record.getReportedZ(), record.getReportedWorld(), record.getChatMessages(),
                            staffUuid, staffName, closedAt, DIRECT_CLOSED, DIRECT_CLOSED_NAME);
                } else {
                    // 旧版可能已留下直接处罚工单。只更新当前这一条，保护已被其他人接管的记录。
                    String sql = "UPDATE " + table + " SET status = 'processed', processed_by = ?, " +
                            "processed_by_name = ?, processed_time = ?, processed_reason_id = ?, processed_reason_name = ? " +
                            "WHERE id = ? AND reported = ? AND reason_id = 'volunteer' AND report_type = 'other' " +
                            "AND status = 'pending' AND processing_by IS NULL AND ban_id IS NULL AND linked_report_id IS NULL";
                    if (db.update(sql, staffUuid, staffName, closedAt, DIRECT_CLOSED, DIRECT_CLOSED_NAME,
                            id, record.getReportedUuid()) != 1) return;
                }
                if (id > 0) logAction(id, staffUuid, staffName, "close", record.getReporterUuid(),
                        record.getReportedUuid(), DIRECT_CLOSED, null);
            } catch (SQLException e) {
                plugin.getLogger().warning("记录直接处罚菜单关闭失败 -> " + e.getMessage());
            }
        });
    }

    // 没有执行处罚的关窗记录仅供审计，不计入被举报次数，也不重新转成待处理举报。
    private static String excludeDirectClose(String prefix) {
        return " AND COALESCE(" + prefix + "processed_reason_id, '') <> '" + DIRECT_CLOSED + "'";
    }

    // 用子查询一次带出两个计数, 不再每条记录多查2次
    private String withCountSql(String where) {
        String t = db.getTablePrefix() + "reports";
        return "SELECT r.*, " +
                "(SELECT COUNT(*) FROM " + t + " r2 WHERE r2.reported = r.reported AND r2.report_time <= r.report_time " +
                "AND r2.status != 'fake'" + excludeDirectClose("r2.") + ") AS beforeCount, " +
                "(SELECT COUNT(*) FROM " + t + " r3 WHERE r3.reported = r.reported AND r3.status != 'fake'" +
                excludeDirectClose("r3.") + ") AS allCount " +
                "FROM " + t + " r " + where;
    }

    private ReportRecord readRecordWithCount(ResultSet rs) throws SQLException {
        ReportRecord record = ReportRecord.fromResultSet(rs);
        record.setReportCount(rs.getInt("beforeCount"));
        record.setReportCounts(rs.getInt("allCount"));
        return record;
    }

    public List<ReportRecord> getPendingReports(int page, int pageSize) {
        List<ReportRecord> reports = new ArrayList<>();
        int offset = (page - 1) * pageSize;
        String sql = withCountSql("WHERE r.status IN ('pending', 'processing') " +
                "ORDER BY r.report_time ASC LIMIT ? OFFSET ?");

        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, pageSize);
            stmt.setInt(2, offset);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    reports.add(readRecordWithCount(rs));
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取举报列表失败 -> " + e.getMessage());
            e.printStackTrace();
        }
        return reports;
    }

    // 按 reported+report_type 合并同组 pending/processing 举报, 主记录取组内 MIN(id)
    public List<ReportRecord> getPendingReportsMerged(int page, int pageSize, String reportType) {
        List<ReportRecord> reports = new ArrayList<>();
        int offset = (page - 1) * pageSize;
        String t = db.getTablePrefix() + "reports";
        String sql = "SELECT r.*, " +
                "(SELECT GROUP_CONCAT(DISTINCT r2.reporter_name SEPARATOR ',') FROM " + t + " r2 " +
                "   WHERE r2.reported = r.reported AND r2.report_type = r.report_type AND r2.status IN ('pending','processing')) AS merged_reporters, " +
                "(SELECT GROUP_CONCAT(DISTINCT r2.reason_name SEPARATOR ',') FROM " + t + " r2 " +
                "   WHERE r2.reported = r.reported AND r2.report_type = r.report_type AND r2.status IN ('pending','processing')) AS merged_reasons, " +
                "(SELECT COUNT(*) FROM " + t + " r3 " +
                "   WHERE r3.reported = r.reported AND r3.report_type = r.report_type AND r3.status IN ('pending','processing')) AS merged_count, " +
                "(SELECT GROUP_CONCAT(r4.id SEPARATOR ',') FROM " + t + " r4 " +
                "   WHERE r4.reported = r.reported AND r4.report_type = r.report_type AND r4.status IN ('pending','processing')) AS merged_ids " +
                "FROM " + t + " r " +
                "WHERE r.id IN (SELECT MIN(id) FROM " + t + " WHERE report_type = ? AND status IN ('pending','processing') GROUP BY reported, report_type) " +
                "ORDER BY r.id ASC LIMIT ? OFFSET ?";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reportType);
            stmt.setInt(2, pageSize);
            stmt.setInt(3, offset);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    ReportRecord record = ReportRecord.fromResultSet(rs);
                    record.setMergedReporterNames(rs.getString("merged_reporters"));
                    record.setMergedReasonNames(rs.getString("merged_reasons"));
                    record.setMergedCount(rs.getInt("merged_count"));
                    record.setMergedReportIds(rs.getString("merged_ids"));
                    reports.add(record);
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取合并举报列表失败 -> " + e.getMessage());
            e.printStackTrace();
        }
        return reports;
    }

    public int getPendingMergedCount(String reportType) {
        String t = db.getTablePrefix() + "reports";
        String sql = "SELECT COUNT(DISTINCT reported) FROM " + t + " WHERE report_type = ? AND status IN ('pending','processing')";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reportType);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取合并举报数量失败 -> " + e.getMessage());
        }
        return 0;
    }

    // 给单条 record 补充合并组字段, 用于 admin GUI 显示合并信息
    public void fillMergedInfo(ReportRecord record) {
        if (record == null || record.getMergedReportIds() != null) return;
        String t = db.getTablePrefix() + "reports";
        String sql = "SELECT " +
                "(SELECT GROUP_CONCAT(DISTINCT r2.reporter_name SEPARATOR ',') FROM " + t + " r2 WHERE r2.reported = ? AND r2.report_type = ? AND r2.status IN ('pending','processing')) AS m_reporters, " +
                "(SELECT GROUP_CONCAT(DISTINCT r2.reason_name SEPARATOR ',') FROM " + t + " r2 WHERE r2.reported = ? AND r2.report_type = ? AND r2.status IN ('pending','processing')) AS m_reasons, " +
                "(SELECT COUNT(*) FROM " + t + " r3 WHERE r3.reported = ? AND r3.report_type = ? AND r3.status IN ('pending','processing')) AS m_count, " +
                "(SELECT GROUP_CONCAT(r4.id SEPARATOR ',') FROM " + t + " r4 WHERE r4.reported = ? AND r4.report_type = ? AND r4.status IN ('pending','processing')) AS m_ids";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, record.getReportedUuid());
            stmt.setString(2, record.getReportType());
            stmt.setString(3, record.getReportedUuid());
            stmt.setString(4, record.getReportType());
            stmt.setString(5, record.getReportedUuid());
            stmt.setString(6, record.getReportType());
            stmt.setString(7, record.getReportedUuid());
            stmt.setString(8, record.getReportType());
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    record.setMergedReporterNames(rs.getString("m_reporters"));
                    record.setMergedReasonNames(rs.getString("m_reasons"));
                    record.setMergedCount(rs.getInt("m_count"));
                    record.setMergedReportIds(rs.getString("m_ids"));
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("填充合并信息失败 -> " + e.getMessage());
        }
    }

    public int getPendingReportCount() {
        String sql = "SELECT COUNT(*) FROM " + db.getTablePrefix() + "reports WHERE status IN ('pending', 'processing')";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            plugin.getLogger().severe("获取举报数量失败 -> " + e.getMessage());
        }
        return 0;
    }
    
    public List<ReportRecord> getProcessedReports(int page, int pageSize) {
        List<ReportRecord> reports = new ArrayList<>();
        int offset = (page - 1) * pageSize;
        String sql = withCountSql("WHERE r.status = 'processed' " +
                "ORDER BY r.processed_time DESC LIMIT ? OFFSET ?");
        
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, pageSize);
            stmt.setInt(2, offset);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    reports.add(readRecordWithCount(rs));
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取已处理举报失败 -> " + e.getMessage());
            e.printStackTrace();
        }
        return reports;
    }
    
    public int getProcessedReportCount() {
        String sql = "SELECT COUNT(*) FROM " + db.getTablePrefix() + "reports WHERE status = 'processed'";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取已处理举报失败 -> " + e.getMessage());
        }
        return 0;
    }

    public int getReportedCountBeforeTime(String reportedUuid, long beforeTime) {
        String sql = "SELECT COUNT(*) FROM " + db.getTablePrefix() + "reports " +
                "WHERE reported = ? AND report_time <= ? AND status != 'fake'" + excludeDirectClose("");
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reportedUuid);
            stmt.setLong(2, beforeTime);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取被举报次数失败 -> " + e.getMessage());
        }
        return 0;
    }

    public int getTotalReportedCount(String reportedUuid) {
        String sql = "SELECT COUNT(*) FROM " + db.getTablePrefix() + "reports " +
                "WHERE reported = ? AND status != 'fake'" + excludeDirectClose("");
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reportedUuid);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取总被举报次数失败 -> " + e.getMessage());
        }
        return 0;
    }

    public ReportRecord getReport(int reportId) {
        String sql = withCountSql("WHERE r.id = ?");
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, reportId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return readRecordWithCount(rs);
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取举报记录失败 -> " + e.getMessage());
        }
        return null;
    }

    public String getStaffNameByUuid(String staffUuid) {
        if (staffUuid == null) return null;
        Player player = Bukkit.getPlayer(UUID.fromString(staffUuid));
        if (player != null) return player.getName();
        String sql = "SELECT name FROM " + db.getTablePrefix() + "players WHERE uuid = ?";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, staffUuid);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getString("name");
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取处理者名称失败 -> " + e.getMessage());
        }
        return staffUuid;
    }

    public ReportRecord getPendingReportByReported(String reportedUuid) {
        String sql = withCountSql("WHERE r.reported = ? AND r.status IN ('pending', 'processing') " +
                "ORDER BY r.report_time DESC LIMIT 1");
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reportedUuid);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return readRecordWithCount(rs);
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取待处理举报失败 -> " + e.getMessage());
        }
        return null;
    }

    public void claimForProcess(int reportId, String staffUuid, String staffName, Consumer<Boolean> callback) {
        db.asyncRun(() -> {
            ReportRecord record = getReport(reportId);
            if (record == null) {
                callbackToMain(callback, false);
                return;
            }
            claimForProcess(reportId, record.getReportedUuid(), record.getReportType(), staffUuid, staffName, callback);
        });
    }

    public void claimForProcess(int reportId, String reportedUuid, String reportType, String staffUuid,
                                String staffName, Consumer<Boolean> callback) {
        claimGroup(reportId, reportedUuid, reportType, "processed", staffUuid, staffName, callback);
    }

    public void finishProcess(int reportId, String staffUuid, String staffName, String reasonId,
                              String reasonName, Consumer<Boolean> callback) {
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET processed_reason_id = ?, " +
                "processed_reason_name = ?, ban_id = ? WHERE id = ?";
        db.asyncRun(() -> {
            boolean ok = false;
            try {
                ReportRecord record = getReport(reportId);
                long processTime = record != null && record.getProcessedTime() > 0
                        ? record.getProcessedTime() : System.currentTimeMillis();
                String banId = record != null ? getLatestBanId(record.getReportedUuid(), processTime) : null; // 取封禁编号
                db.update(sql, reasonId, reasonName, banId, reportId);
                if (record != null) {
                    linkOtherReports(record.getReportedUuid(), record.getReportType(), reportId,
                            staffUuid, staffName, processTime, reasonId, reasonName, banId);
                    logAction(reportId, staffUuid, staffName, "process", record.getReporterUuid(),
                            record.getReportedUuid(), reasonId, null);
                }
                ok = true;
            } catch (SQLException e) {
                plugin.getLogger().warning("完成举报处理失败 -> " + e.getMessage());
            }
            callbackToMain(callback, ok);
        });
    }

    public void releaseProcessClaim(int reportId, String staffUuid) {
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET status = 'pending', " +
                "processed_by = NULL, processed_by_name = NULL, processed_time = NULL " +
                "WHERE reported = ? AND (report_type = ? OR (reason_id = 'volunteer' AND report_type = 'other')) " +
                "AND processed_by = ? AND status = 'processed' " +
                "AND processed_time = ? AND ban_id IS NULL" + excludeDirectClose("");
        db.asyncRun(() -> {
            ReportRecord record = getReport(reportId);
            if (record == null) return;
            try {
                db.update(sql, record.getReportedUuid(), record.getReportType(), staffUuid, record.getProcessedTime());
            } catch (SQLException e) {
                plugin.getLogger().warning("回滚举报处理状态失败 -> " + e.getMessage());
            }
        });
    }

    private void callbackToMain(Consumer<Boolean> callback, boolean result) {
        if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, () -> callback.accept(result));
        }
    }

    private void claimGroup(int reportId, String reportedUuid, String reportType, String newStatus,
                            String staffUuid, String staffName, Consumer<Boolean> callback) {
        long processTime = System.currentTimeMillis();
        String lockSql = "SELECT status FROM " + db.getTablePrefix() + "reports WHERE id = ? FOR UPDATE";
        String updateSql = "UPDATE " + db.getTablePrefix() + "reports SET status = ?, " +
                "processed_by = ?, processed_by_name = ?, processed_time = ?, processing_by = NULL " +
                "WHERE reported = ? AND (report_type = ? OR (? = 'processed' AND reason_id = 'volunteer' AND report_type = 'other')) " +
                "AND status IN ('pending', 'processing')";
        db.asyncRun(() -> {
            boolean ok = false;
            try (Connection conn = db.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    boolean clickable = false;
                    try (PreparedStatement lockStmt = conn.prepareStatement(lockSql)) {
                        lockStmt.setInt(1, reportId);
                        try (ResultSet rs = lockStmt.executeQuery()) {
                            if (rs.next()) {
                                String status = rs.getString("status");
                                clickable = "pending".equals(status) || "processing".equals(status);
                            }
                        }
                    }
                    if (!clickable) {
                        conn.rollback();
                        callbackToMain(callback, false);
                        return;
                    }
                    int rows;
                    try (PreparedStatement updateStmt = conn.prepareStatement(updateSql)) {
                        updateStmt.setString(1, newStatus);
                        updateStmt.setString(2, staffUuid);
                        updateStmt.setString(3, staffName);
                        updateStmt.setLong(4, processTime);
                        updateStmt.setString(5, reportedUuid);
                        updateStmt.setString(6, reportType);
                        updateStmt.setString(7, newStatus);
                        rows = updateStmt.executeUpdate();
                    }
                    if (rows >= 1) {
                        conn.commit();
                        ok = true;
                    } else {
                        conn.rollback();
                    }
                } catch (SQLException e) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {}
                    plugin.getLogger().warning("抢占举报处理失败 -> id=" + reportId + ", " + e.getMessage());
                } finally {
                    try {
                        conn.setAutoCommit(true);
                    } catch (SQLException ignored) {}
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("抢占举报处理失败 -> id=" + reportId + ", " + e.getMessage());
            }
            callbackToMain(callback, ok);
        });
    }

    public void processReport(int reportId, String staffUuid, String staffName, String reasonId, String reasonName) {
        claimForProcess(reportId, staffUuid, staffName, ok -> {
            if (ok) {
                finishProcess(reportId, staffUuid, staffName, reasonId, reasonName, result -> {});
            }
        });
    }

    private String getLatestBanId(String reportedUuid, long processTime) {
        String litebansDb = plugin.getConfig().getString("database.litebans_database", "");
        String tableName;
        if (litebansDb != null && !litebansDb.isEmpty()) {
            tableName = litebansDb + ".litebans_bans";
        } else {
            tableName = "litebans_bans";
        }
        
        String sql = "SELECT id FROM " + tableName + " WHERE uuid = ? AND time >= ? ORDER BY id DESC LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            long searchTime = processTime - 300000;
            // Litebans 存带横杠 UUID, AerReport 也存带横杠, 直接匹配
            stmt.setString(1, reportedUuid);
            stmt.setLong(2, searchTime);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return String.valueOf(rs.getInt("id"));
            }
        } catch (SQLException e) {
            plugin.getLogger().warning("查询封禁ID失败 -> " + e.getMessage());
        }
        return null;
    }
    
    public void processReport(int reportId, String staffUuid, String staffName, String reasonId) {
        String reasonName = reasonId;
        if (plugin.getConfigManager() != null) {
            ReasonConfig reason = plugin.getConfigManager().getReason(reasonId);
            if (reason != null) reasonName = reason.getName();
        }
        processReport(reportId, staffUuid, staffName, reasonId, reasonName);
    }

    public void claimForFake(int reportId, String staffUuid, String staffName, Consumer<Boolean> callback) {
        db.asyncRun(() -> {
            ReportRecord record = getReport(reportId);
            if (record == null) {
                callbackToMain(callback, false);
                return;
            }
            claimForFake(reportId, record.getReportedUuid(), record.getReportType(), staffUuid, staffName, callback);
        });
    }

    public void claimForFake(int reportId, String reportedUuid, String reportType, String staffUuid,
                             String staffName, Consumer<Boolean> callback) {
        claimGroup(reportId, reportedUuid, reportType, "fake", staffUuid, staffName, callback);
    }

    public void finishFake(int reportId, String staffUuid, String staffName, Consumer<Boolean> callback) {
        db.asyncRun(() -> {
            boolean ok = false;
            try {
                ReportRecord record = getReport(reportId);
                if (record != null) {
                    long processTime = record.getProcessedTime() > 0
                            ? record.getProcessedTime() : System.currentTimeMillis();
                    logAction(reportId, staffUuid, staffName, "fake", record.getReporterUuid(),
                            record.getReportedUuid(), "虚假举报", null);
                    linkGroupReports(record.getReportedUuid(), record.getReportType(), reportId, processTime);
                    ok = true;
                }
            } catch (Exception e) {
                plugin.getLogger().warning("完成虚假举报判定失败 -> " + e.getMessage());
            }
            callbackToMain(callback, ok);
        });
    }

    public void markAsFake(int reportId, String staffUuid, String staffName) {
        claimForFake(reportId, staffUuid, staffName, ok -> {
            if (ok) {
                finishFake(reportId, staffUuid, staffName, result -> {});
            }
        });
    }

    // 按 reported+report_type 批量虚假举报, 不影响另一类型
    public void batchMarkAsFakeByType(String reportedUuid, String reportType, int excludeReportId, String staffUuid, String staffName) {
        long processTime = System.currentTimeMillis();
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET status = 'fake', " +
                "processed_by = ?, processed_by_name = ?, processed_time = ?, linked_report_id = ?, processing_by = NULL " +
                "WHERE reported = ? AND report_type = ? AND status IN ('pending', 'processing') AND id != ?";
        db.asyncRun(() -> {
            try {
                int count = db.update(sql, staffUuid, staffName, processTime, excludeReportId, reportedUuid, reportType, excludeReportId);
                plugin.getLogger().info("批量判定虚假举报(按类型): reportedUuid=" + reportedUuid +
                        ", reportType=" + reportType + ", 更新了 " + count + " 条记录");
            } catch (SQLException e) {
                plugin.getLogger().severe("批量判定虚假举报失败 -> " + e.getMessage());
                e.printStackTrace();
            }
        });
    }

    private void linkGroupReports(String reportedUuid, String reportType, int reportId, long processTime) {
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET linked_report_id = ? " +
                "WHERE reported = ? AND report_type = ? AND id != ? AND processed_time = ?" + excludeDirectClose("");
        try {
            db.update(sql, reportId, reportedUuid, reportType, reportId, processTime);
        } catch (SQLException e) {
            plugin.getLogger().severe("关联其他举报失败 -> " + e.getMessage());
        }
    }

    // 组内状态与处理人已由 claim 批量写入, 这里只补 linked_report_id
    private void linkOtherReports(String reportedUuid, String reportType, int reportId,
                                  String staffUuid, String staffName, long processTime,
                                  String reasonId, String reasonName, String banId) {
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET linked_report_id = ? " +
                "WHERE reported = ? AND (report_type = ? OR (reason_id = 'volunteer' AND report_type = 'other')) " +
                "AND id != ? AND status = 'processed' AND processed_by = ? AND processed_time = ?" + excludeDirectClose("");
        try {
            db.update(sql, reportId, reportedUuid, reportType, reportId, staffUuid, processTime);
        } catch (SQLException e) {
            plugin.getLogger().severe("关联其他举报失败 -> " + e.getMessage());
        }
    }

    public void asyncFullResetAllData(Player player) {
        db.asyncRun(() -> {
            int count = fullResetAllData();
            java.util.Map<String, String> placeholders = new java.util.HashMap<>();
            placeholders.put("count", String.valueOf(count));
            final int finalCount = count;
            org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
                player.sendMessage(plugin.getConfigManager().getMessage("admin.fullreset-success", placeholders));
                plugin.getLogger().info(player.getName() + " 执行了完全重置操作，清空了 " + finalCount + " 条数据");
            });
        });
    }

    private void logAction(int reportId, String staffUuid, String staffName, String action,
                          String reporterUuid, String reportedUuid, String reasonId, Integer linkedReportId) {
        long time = System.currentTimeMillis();
        String sql = "INSERT INTO " + db.getTablePrefix() + "logs " +
                "(report_id, staff_uuid, staff_name, action, reporter_uuid, reported_uuid, " +
                "reason_id, linked_report_id, time) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try {
            db.update(sql, reportId, staffUuid, staffName, action, reporterUuid, reportedUuid, 
                    reasonId, linkedReportId, time);
        } catch (SQLException e) {
            plugin.getLogger().severe("记录操作日志失败 -> " + e.getMessage());
        }
    }

    public PlayerInfo getOrCreatePlayerInfo(UUID uuid, String name) {
        String sql = "SELECT * FROM " + db.getTablePrefix() + "players WHERE uuid = ?";
        PlayerInfo existing = null;
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, uuid.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) existing = PlayerInfo.fromResultSet(rs);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("获取玩家信息失败 -> " + e.getMessage());
            return null;
        }
        if (existing != null) return existing;
        String insertSql = "INSERT INTO " + db.getTablePrefix() + "players " +
                "(uuid, name, current_server, last_online, is_online) VALUES (?, ?, ?, ?, ?)";
        try {
            db.update(insertSql, uuid.toString(), name, plugin.getServerName(),
                    System.currentTimeMillis(), true);
        } catch (SQLException e) {
            plugin.getLogger().severe("获取玩家信息失败 -> " + e.getMessage());
            return null;
        }
        PlayerInfo info = new PlayerInfo();
        info.setUuid(uuid.toString());
        info.setName(name);
        info.setReportCount(0);
        info.setReportedCount(0);
        info.setCurrentServer(plugin.getServerName());
        info.setOnline(true);
        return info;
    }

    public void updatePlayerInfo(UUID uuid, String name, String server, boolean online) {
        String sql = "INSERT INTO " + db.getTablePrefix() + "players " +
                "(uuid, name, current_server, last_online, is_online) VALUES (?, ?, ?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE name = ?, current_server = ?, last_online = ?, is_online = ?";
        long time = System.currentTimeMillis();
        db.asyncRun(() -> {
            try {
                db.update(sql, uuid.toString(), name, server, time, online, name, server, time, online);
            } catch (SQLException e) {
                plugin.getLogger().severe("更新玩家信息失败 -> " + e.getMessage());
            }
        });
    }

    public void incrementReportCount(UUID uuid, String name) {
        String sql = "INSERT INTO " + db.getTablePrefix() + "players " +
                "(uuid, name, report_count) VALUES (?, ?, 1) " +
                "ON DUPLICATE KEY UPDATE report_count = report_count + 1";
        db.asyncRun(() -> {
            try {
                db.update(sql, uuid.toString(), name);
            } catch (SQLException e) {
                plugin.getLogger().severe("更新举报次数失败 -> " + e.getMessage());
            }
        });
    }

    public void incrementReportedCount(UUID uuid, String name) {
        String sql = "INSERT INTO " + db.getTablePrefix() + "players " +
                "(uuid, name, reported_count) VALUES (?, ?, 1) " +
                "ON DUPLICATE KEY UPDATE reported_count = reported_count + 1";
        db.asyncRun(() -> {
            try {
                db.update(sql, uuid.toString(), name);
            } catch (SQLException e) {
                plugin.getLogger().severe("更新被举报次数失败 -> " + e.getMessage());
            }
        });
    }

    public int resetAllReports() {
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET status = 'pending', " +
                "processing_by = NULL, processing_time = NULL, processed_by = NULL, processed_by_name = NULL, " +
                "processed_time = NULL, processed_reason_id = NULL, processed_reason_name = NULL, " +
                "ban_id = NULL, linked_report_id = NULL WHERE ban_id IS NULL" + excludeDirectClose("");
        try {
            return db.update(sql);
        } catch (SQLException e) {
            plugin.getLogger().severe("重置所有举报失败 -> " + e.getMessage());
            return 0;
        }
    }

    public int getPlayerPage(UUID uuid) {return playerPages.getOrDefault(uuid, 1);}
    public int getStaffPage(UUID uuid) {return staffPages.getOrDefault(uuid, 1);}
    public String getStaffReportType(UUID uuid) {return staffReportType.getOrDefault(uuid, "behaviour");}
    public ReportRecord getSelectedReport(UUID uuid) {return selectedReports.get(uuid);}

    public void setPlayerPage(UUID uuid, int page) {playerPages.put(uuid, page);}
    public void setStaffPage(UUID uuid, int page) {staffPages.put(uuid, page);}
    public void setStaffReportType(UUID uuid, String type) {staffReportType.put(uuid, type);}
    public void setSelectedReport(UUID uuid, ReportRecord record) {selectedReports.put(uuid, record);}
    public void removeSelectedReport(UUID uuid) {selectedReports.remove(uuid);}
    public void cleanupPlayerData(UUID uuid) {
        cooldowns.remove(uuid);
        playerPages.remove(uuid);
        staffPages.remove(uuid);
        staffReportType.remove(uuid);
        selectedReports.remove(uuid);
    }
    
    public int fullResetAllData() {
        int totalCount = 0;
        try {
            String reportsSql = "DELETE FROM " + db.getTablePrefix() + "reports";
            int reportsCount = db.update(reportsSql);
            totalCount += reportsCount;
            plugin.getLogger().info("已清空 " + reportsCount + " 条举报记录");

            String playersSql = "DELETE FROM " + db.getTablePrefix() + "players";
            int playersCount = db.update(playersSql);
            totalCount += playersCount;
            plugin.getLogger().info("已清空 " + playersCount + " 条玩家数据");

            String logsSql = "DELETE FROM " + db.getTablePrefix() + "logs";
            int logsCount = db.update(logsSql);
            totalCount += logsCount;
            plugin.getLogger().info("已清空 " + logsCount + " 条操作日志");

            try {
                db.update("ALTER TABLE " + db.getTablePrefix() + "reports AUTO_INCREMENT = 1");
                db.update("ALTER TABLE " + db.getTablePrefix() + "players AUTO_INCREMENT = 1");
                db.update("ALTER TABLE " + db.getTablePrefix() + "logs AUTO_INCREMENT = 1");
            } catch (SQLException e) {}
            cooldowns.clear();
            playerPages.clear();
            staffPages.clear();
            staffReportType.clear();
            selectedReports.clear();
        } catch (SQLException e) {
            plugin.getLogger().severe("full reset失败 -> " + e.getMessage());
            e.printStackTrace();
        }
        
        return totalCount;
    }
}
