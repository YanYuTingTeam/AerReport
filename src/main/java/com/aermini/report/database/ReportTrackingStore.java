package com.aermini.report.database;

import com.aermini.report.models.ReportRecord;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** 所有子服共享举报表。锁定的是同一个被举报人、同一种类型的整组待处理记录。 */
public final class ReportTrackingStore {
    public static final long LEASE_MS = 60_000L;
    private static final String PENDING = "status IN ('pending','processing')";
    private static final String RELEASE = "status='pending', processing_by=NULL, processing_time=NULL, auto_follow=FALSE";
    private final DatabaseManager db;
    private final String reports;

    public ReportTrackingStore(DatabaseManager db) {
        this.db = db;
        reports = db.getTablePrefix() + "reports";
    }

    private interface Transaction<T> {
        T run(Connection conn) throws SQLException;
    }

    private <T> T transaction(Transaction<T> work) throws SQLException {
        // 切服时旧服的心跳与新服的操作可能竞争同一批记录。只重试数据库已回滚的死锁。
        for (int attempt = 1; ; attempt++) {
            try {
                return runOnce(work);
            } catch (SQLException e) {
                if (attempt >= 3 || (e.getErrorCode() != 1213 && !"40001".equals(e.getSQLState()))) throw e;
            }
        }
    }

    private <T> T runOnce(Transaction<T> work) throws SQLException {
        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            try {
                T result = work.run(conn);
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    private static PreparedStatement prepare(Connection conn, String sql, Object... args) throws SQLException {
        PreparedStatement stmt = conn.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
            return stmt;
        } catch (SQLException e) {
            stmt.close();
            throw e;
        }
    }

    private static int update(Connection conn, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = prepare(conn, sql, args)) {
            return stmt.executeUpdate();
        }
    }

    public ReportRecord current(String staff) throws SQLException {
        try (Connection conn = db.getConnection()) {
            return current(conn, staff, false);
        }
    }

    private ReportRecord current(Connection conn, String staff, boolean lock) throws SQLException {
        String sql = "SELECT * FROM " + reports + " WHERE processing_by=? AND status='processing' " +
                "AND processing_time>? ORDER BY id LIMIT 1" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement stmt = prepare(conn, sql, staff, System.currentTimeMillis() - LEASE_MS);
             ResultSet rs = stmt.executeQuery()) {
            return rs.next() ? ReportRecord.fromResultSet(rs) : null;
        }
    }

    // 处罚、判假、接手共用行锁。不能只校验被点击的 id，追踪期间同组还可能新增举报。
    private boolean lockGroup(Connection conn, int id, String target, String type, String staff,
                              boolean includeDirect) throws SQLException {
        String sql = "SELECT id, report_type, status, processing_by, processing_time FROM " + reports +
                " WHERE reported=? AND (" + PENDING +
                // 普通 /vtn 没有 processing_by，等待播报回执时也不能被另一张新工单重复处罚。
                " OR (status='processed' AND processed_time>? AND processed_reason_id IS NULL AND linked_report_id IS NULL))" +
                " AND (report_type=? OR (? AND reason_id='volunteer' AND report_type='other')" +
                " OR (? AND (processing_by IS NOT NULL OR status='processed'))) ORDER BY id FOR UPDATE";
        boolean found = false;
        long cutoff = System.currentTimeMillis() - LEASE_MS;
        try (PreparedStatement stmt = prepare(conn, sql, target, cutoff, type, includeDirect, "other".equals(type));
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                if ("processed".equals(rs.getString("status"))) return false;
                if (rs.getInt("id") == id && type.equals(rs.getString("report_type"))) found = true;
                if ("processing".equals(rs.getString("status")) && rs.getLong("processing_time") > cutoff
                        && !staff.equals(rs.getString("processing_by"))) return false;
            }
        }
        return found;
    }

    public ReportRecord start(ReportRecord record, String staff, String name) throws SQLException {
        return transaction(conn -> {
            // 对同一志愿者的两个跨服请求串行化，避免同时追踪两组。
            update(conn, "INSERT INTO " + db.getTablePrefix() + "players (uuid, name) VALUES (?, ?) " +
                    "ON DUPLICATE KEY UPDATE name=?", staff, name, name);
            ReportRecord active = current(conn, staff, false);
            if (active != null) return active.getId() == record.getId() ? active : null;
            // 等待命令执行结果的追踪仍可能回滚，期间不能另开一组。
            try (PreparedStatement stmt = prepare(conn, "SELECT id FROM " + reports +
                    " WHERE processing_by=? AND status='processed' AND processing_time>? LIMIT 1",
                    staff, System.currentTimeMillis() - LEASE_MS);
                 ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return null;
            }
            String target = record.getReportedUuid();
            String type = record.getReportType();
            if (!lockGroup(conn, record.getId(), target, type, staff, false)) return null;
            update(conn, "UPDATE " + reports + " SET status='processing', processing_by=?, processing_time=?, " +
                    "auto_follow=FALSE WHERE reported=? AND report_type=? AND " + PENDING,
                    staff, System.currentTimeMillis(), target, type);
            return current(conn, staff, true);
        });
    }

    public boolean claim(int id, String target, String type, String staff, String name,
                         boolean punish, long time) throws SQLException {
        return transaction(conn -> {
            if (!lockGroup(conn, id, target, type, staff, punish)) return false;
            // 处罚命令失败时还要恢复原追踪。成功后由 finishProcess 清理，判假无需等待命令。
            String clear = punish ? ""
                    : ", processing_by=NULL, processing_time=NULL, auto_follow=FALSE";
            return update(conn, "UPDATE " + reports + " SET status=?, processed_by=?, processed_by_name=?, processed_time=?" +
                    clear + " WHERE reported=? AND (report_type=? OR (? AND reason_id='volunteer' AND report_type='other')) " +
                    "AND " + PENDING, punish ? "processed" : "fake", staff, name, time, target, type, punish) > 0;
        });
    }

    public boolean setAutoFollow(int id, String staff, boolean enabled) throws SQLException {
        return change(id, staff, enabled, false);
    }

    public boolean release(int id, String staff) throws SQLException {
        return change(id, staff, null, true);
    }

    public boolean renew(int id, String staff) throws SQLException {
        return change(id, staff, null, false);
    }

    private boolean change(int id, String staff, Boolean follow, boolean release) throws SQLException {
        return transaction(conn -> {
            ReportRecord active = current(conn, staff, true);
            if (active == null || active.getId() != id) return false;
            String where = " WHERE processing_by=? AND status='processing' AND reported=? AND report_type=?";
            if (release) {
                update(conn, "UPDATE " + reports + " SET " + RELEASE + where,
                        staff, active.getReportedUuid(), active.getReportType());
            } else {
                update(conn, "UPDATE " + reports + " SET processing_time=?, auto_follow=?" + where,
                        System.currentTimeMillis(), follow == null ? active.isAutoFollow() : follow,
                        staff, active.getReportedUuid(), active.getReportType());
            }
            return true;
        });
    }

    public int expire() throws SQLException {
        return db.update("UPDATE " + reports + " SET " + RELEASE +
                " WHERE status='processing' AND (processing_time IS NULL OR processing_time<=?)",
                System.currentTimeMillis() - LEASE_MS);
    }
}
