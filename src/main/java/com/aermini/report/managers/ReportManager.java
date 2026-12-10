package com.aermini.report.managers;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import com.aermini.report.AerReport;
import com.aermini.report.database.DatabaseManager;
import com.aermini.report.managers.ConfigManager.ReasonConfig;
import com.aermini.report.models.PlayerInfo;
import com.aermini.report.models.ReportRecord;
import com.aermini.report.utils.RedisKeys;
import redis.clients.jedis.params.SetParams;

public class ReportManager {

    private final AerReport plugin;
    private final DatabaseManager db;
    private final java.util.concurrent.ConcurrentHashMap<UUID, Long> cooldowns;
    private final java.util.concurrent.ConcurrentHashMap<UUID, Integer> playerPages; // vt页码
    private final java.util.concurrent.ConcurrentHashMap<UUID, Integer> staffPages; // vtn页码
    private final java.util.concurrent.ConcurrentHashMap<UUID, String> staffReportType; // 志愿者当前查看的举报类型 behaviour/chat
    private final java.util.concurrent.ConcurrentHashMap<UUID, ReportRecord> selectedReports;
    public ReportManager(AerReport plugin) {
        this.plugin = plugin;
        this.db = plugin.getDatabaseManager();
        this.cooldowns = new java.util.concurrent.ConcurrentHashMap<>();
        this.playerPages = new java.util.concurrent.ConcurrentHashMap<>();
        this.staffPages = new java.util.concurrent.ConcurrentHashMap<>();
        this.staffReportType = new java.util.concurrent.ConcurrentHashMap<>();
        this.selectedReports = new java.util.concurrent.ConcurrentHashMap<>();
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

    public int createReport(Player reporter, String reportedUuid, String reportedName,
                            String reasonId, String reasonName, String reportType, String chatMessages) {
        UUID targetId = UUID.fromString(reportedUuid);
        ReportRecord record;
        if (Bukkit.isPrimaryThread()) {
            record = captureReport(reporter, targetId, reportedName);
        } else {
            try {
                record = Bukkit.getScheduler().callSyncMethod(plugin,
                        () -> captureReport(reporter, targetId, reportedName)).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            } catch (ExecutionException e) {
                plugin.getLogger().severe("采集举报位置失败 -> " + e.getCause());
                return -1;
            }
        }
        return createReport(record, reasonId, reasonName, reportType, chatMessages);
    }

    public ReportRecord captureReport(Player reporter, UUID reportedId, String reportedName) {
        ReportRecord record = new ReportRecord();
        record.setServer(plugin.getServerName());
        record.setReporterUuid(reporter.getUniqueId().toString());
        record.setReporterName(reporter.getName());
        record.setReportedUuid(reportedId.toString());
        record.setReportedName(reportedName);
        record.setReportTime(System.currentTimeMillis());
        Location loc = reporter.getLocation();
        record.setServerX(loc.getX());
        record.setServerY(loc.getY());
        record.setServerZ(loc.getZ());
        record.setServerWorld(loc.getWorld().getName());
        Player reportedPlayer = plugin.getServer().getPlayer(reportedId);
        if (reportedPlayer != null && reportedPlayer.isOnline()) {
            Location reportedLoc = reportedPlayer.getLocation();
            record.setReportedX(reportedLoc.getX());
            record.setReportedY(reportedLoc.getY());
            record.setReportedZ(reportedLoc.getZ());
            record.setReportedWorld(reportedLoc.getWorld().getName());
        }
        return record;
    }

    public int createReport(ReportRecord record, String reasonId, String reasonName, String reportType,
                            String chatMessages) {
        return insertReport(record, reasonId, reasonName, reportType, chatMessages, false);
    }

    public void claimDirectPunishment(ReportRecord draft, IntConsumer callback) {
        db.asyncRun(() -> {
            int id = insertReport(draft, draft.getReasonId(), draft.getReasonName(),
                    draft.getReportType(), draft.getChatMessages(), true);
            if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> callback.accept(id));
        });
    }

    public void discardDirectPunishment(int id, String staffUuid) {
        db.asyncRun(() -> {
            try {
                db.update("DELETE FROM " + db.getTablePrefix() + "reports WHERE id = ? AND processed_by = ? " +
                        "AND reason_id = 'volunteer' AND report_type = 'other' AND processed_reason_id IS NULL", id, staffUuid);
            } catch (SQLException e) {
                plugin.getLogger().warning("撤销未执行的直接处罚失败 -> " + e.getMessage());
            }
        });
    }

    private int insertReport(ReportRecord record, String reasonId, String reasonName, String reportType,
                             String chatMessages, boolean directPunishment) {
        String sql = "INSERT INTO " + db.getTablePrefix() + "reports " +
                "(server, reporter, reporter_name, reported, reported_name, reason_id, reason_name, " +
                "report_type, report_time, server_x, server_y, server_z, server_world, " +
                "reported_x, reported_y, reported_z, reported_world, chat_messages, status, " +
                "processed_by, processed_by_name, processed_time) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try {
            return db.insertAndGetId(sql, record.getServer(), record.getReporterUuid(), record.getReporterName(),
                    record.getReportedUuid(), record.getReportedName(), reasonId, reasonName, reportType,
                    record.getReportTime(), record.getServerX(), record.getServerY(), record.getServerZ(),
                    record.getServerWorld(), record.getReportedX(), record.getReportedY(), record.getReportedZ(),
                    record.getReportedWorld(), chatMessages, directPunishment ? "processed" : "pending",
                    directPunishment ? record.getReporterUuid() : null,
                    directPunishment ? record.getReporterName() : null,
                    directPunishment ? System.currentTimeMillis() : null);
        } catch (SQLException e) {
            plugin.getLogger().severe("创建举报失败 -> " + e.getMessage());
            e.printStackTrace();
            return -1;
        }
    }

    // 用子查询一次带出两个计数, 不再每条记录多查2次
    private String withCountSql(String where) {
        String t = db.getTablePrefix() + "reports";
        return "SELECT r.*, " +
                "(SELECT COUNT(*) FROM " + t + " r2 WHERE r2.reported = r.reported AND r2.report_time <= r.report_time AND r2.status != 'fake') AS beforeCount, " +
                "(SELECT COUNT(*) FROM " + t + " r3 WHERE r3.reported = r.reported AND r3.status != 'fake') AS allCount " +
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
        String sql = "SELECT r.* FROM (SELECT reported, MIN(id) AS first_id FROM " + t +
                " WHERE report_type = ? AND status IN ('pending','processing') GROUP BY reported " +
                "ORDER BY first_id LIMIT ? OFFSET ?) g JOIN " + t + " r ON r.reported = g.reported " +
                "WHERE r.report_type = ? AND r.status IN ('pending','processing') ORDER BY g.first_id, r.id";
        try (Connection conn = db.getConnection(); PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, reportType);
            stmt.setInt(2, pageSize);
            stmt.setInt(3, offset);
            stmt.setString(4, reportType);
            try (ResultSet rs = stmt.executeQuery()) {
                java.util.Map<String, List<ReportRecord>> groups = new java.util.LinkedHashMap<>();
                while (rs.next()) {
                    ReportRecord row = ReportRecord.fromResultSet(rs);
                    groups.computeIfAbsent(row.getReportedUuid(), key -> new ArrayList<>()).add(row);
                }
                for (List<ReportRecord> group : groups.values()) {
                    ReportRecord first = group.get(0);
                    first.setReviewedReports(group);
                    reports.add(first);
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
        if (record == null || record.getId() <= 0 || record.getMergedReportIds() != null) return;
        String sql = "SELECT * FROM " + db.getTablePrefix() + "reports WHERE reported = ? AND report_type = ? " +
                "AND status IN ('pending','processing') ORDER BY id";
        try (Connection conn = db.getConnection(); PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, record.getReportedUuid());
            stmt.setString(2, record.getReportType());
            try (ResultSet rs = stmt.executeQuery()) {
                List<ReportRecord> rows = new ArrayList<>();
                boolean includesRecord = false;
                while (rs.next()) {
                    ReportRecord member = ReportRecord.fromResultSet(rs);
                    rows.add(member);
                    if (member.getId() == record.getId()) includesRecord = true;
                }
                if (includesRecord) record.setReviewedReports(rows);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("填充合并信息失败 -> " + e.getMessage());
        }
    }

    public int getPendingReportCount() {
        String sql = "SELECT COUNT(*) FROM " + db.getTablePrefix() + "reports WHERE status IN ('pending', 'processing') " +
                "AND NOT (reason_id = 'volunteer' AND report_type = 'other')";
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
                "WHERE reported = ? AND report_time <= ? AND status != 'fake'";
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
                "WHERE reported = ? AND status != 'fake'";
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
                "AND NOT (r.reason_id = 'volunteer' AND r.report_type = 'other') " +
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
        claimGroup(reportId, reportedUuid, reportType, null, "processed", staffUuid, staffName, callback);
    }

    public void claimForProcess(ReportRecord reviewed, String staffUuid, String staffName, Consumer<Boolean> callback) {
        claimGroup(reviewed.getId(), reviewed.getReportedUuid(), reviewed.getReportType(), reviewed.getMergedReportIds(),
                "processed", staffUuid, staffName, callback);
    }

    public void finishProcess(int reportId, String staffUuid, String staffName, String reasonId,
                              String reasonName, Consumer<Boolean> callback) {
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET processed_reason_id = ?, " +
                "processed_reason_name = ?, ban_id = CASE WHEN id = ? THEN ? ELSE ban_id END " +
                "WHERE id = ? OR linked_report_id = ?";
        db.asyncRun(() -> {
            boolean ok = false;
            try {
                ReportRecord record = getReport(reportId);
                long processTime = record != null && record.getProcessedTime() > 0
                        ? record.getProcessedTime() : System.currentTimeMillis();
                String banId = record != null ? getLatestBanId(record.getReportedUuid(), processTime) : null; // 取封禁编号
                db.update(sql, reasonId, reasonName, reportId, banId, reportId, reportId);
                if (record != null) {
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
        String sql = "UPDATE " + db.getTablePrefix() + "reports SET status = 'pending', linked_report_id = NULL, " +
                "processed_by = NULL, processed_by_name = NULL, processed_time = NULL " +
                "WHERE (id = ? OR linked_report_id = ?) " +
                "AND processed_by = ? AND status = 'processed' " +
                "AND processed_time = ? AND ban_id IS NULL";
        db.asyncRun(() -> {
            ReportRecord record = getReport(reportId);
            if (record == null) return;
            try {
                db.update(sql, reportId, reportId, staffUuid, record.getProcessedTime());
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

    private void claimGroup(int reportId, String reportedUuid, String reportType, String reviewedIds, String newStatus,
                            String staffUuid, String staffName, Consumer<Boolean> callback) {
        long processTime = System.currentTimeMillis();
        String[] ids = reviewedIds == null ? new String[]{String.valueOf(reportId)} : reviewedIds.split(",");
        String lockSql = "SELECT status FROM " + db.getTablePrefix() + "reports WHERE id = ? FOR UPDATE";
        String updateSql = "UPDATE " + db.getTablePrefix() + "reports SET status = ?, " +
                "processed_by = ?, processed_by_name = ?, processed_time = ?, processing_by = NULL, " +
                "linked_report_id = CASE WHEN id = ? THEN NULL ELSE ? END " +
                "WHERE reported = ? AND report_type = ? AND status IN ('pending', 'processing') " +
                "AND id IN (" + String.join(",", java.util.Collections.nCopies(ids.length, "?")) + ")";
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
                        updateStmt.setInt(5, reportId);
                        updateStmt.setInt(6, reportId);
                        updateStmt.setString(7, reportedUuid);
                        updateStmt.setString(8, reportType);
                        for (int i = 0; i < ids.length; i++) updateStmt.setInt(9 + i, Integer.parseInt(ids[i]));
                        rows = updateStmt.executeUpdate();
                    }
                    if (rows == ids.length) {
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
        claimGroup(reportId, reportedUuid, reportType, null, "fake", staffUuid, staffName, callback);
    }

    public void claimForFake(ReportRecord reviewed, String staffUuid, String staffName, Consumer<Boolean> callback) {
        claimGroup(reviewed.getId(), reviewed.getReportedUuid(), reviewed.getReportType(), reviewed.getMergedReportIds(),
                "fake", staffUuid, staffName, callback);
    }

    public void finishFake(int reportId, String staffUuid, String staffName, Consumer<Boolean> callback) {
        db.asyncRun(() -> {
            boolean ok = false;
            try {
                ReportRecord record = getReport(reportId);
                if (record != null) {
                    logAction(reportId, staffUuid, staffName, "fake", record.getReporterUuid(),
                            record.getReportedUuid(), "虚假举报", null);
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
                "ban_id = NULL, linked_report_id = NULL WHERE ban_id IS NULL AND " +
                "(linked_report_id IS NULL OR linked_report_id NOT IN (SELECT id FROM " +
                "(SELECT DISTINCT id FROM " + db.getTablePrefix() + "reports WHERE ban_id IS NOT NULL) banned))";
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
