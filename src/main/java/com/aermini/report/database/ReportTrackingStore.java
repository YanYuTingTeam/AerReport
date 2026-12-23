package com.aermini.report.database;

import com.aermini.report.models.ReportRecord;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 所有子服共享举报表。锁定的是同一个被举报人、同一种类型的整组待处理记录。 */
public final class ReportTrackingStore {
    public static final long LEASE_MS = 60_000L;
    private static final String PENDING = "status IN ('pending','processing')";
    private static final String CLEAR_TRACKING = "processing_by=NULL, processing_time=NULL, processing_since=NULL, auto_follow=FALSE";
    private static final String RELEASE = "status='pending', " + CLEAR_TRACKING;
    private static final String SYSTEM = "00000000-0000-0000-0000-000000000000";
    private static final String OFFLINE = "bungee_disconnect";
    private final DatabaseManager db;
    private final String reports;
    private final String disconnects;

    public ReportTrackingStore(DatabaseManager db) {
        this.db = db;
        reports = db.getTablePrefix() + "reports";
        disconnects = db.getTablePrefix() + "disconnects";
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
        return start(record, staff, name, System.currentTimeMillis());
    }

    public ReportRecord start(ReportRecord record, String staff, String name, long requestedAt) throws SQLException {
        return transaction(conn -> {
            // 点击后可能在数据库队列中等待，不能让断线前的旧请求重新领取工单。
            if (lastDisconnect(conn, staff) >= requestedAt) return null;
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
                    "processing_since=?, auto_follow=FALSE WHERE reported=? AND report_type=? AND " + PENDING,
                    staff, System.currentTimeMillis(), requestedAt, target, type);
            return current(conn, staff, true);
        });
    }

    public boolean claim(int id, String target, String type, String staff, String name,
                         boolean punish, long time) throws SQLException {
        return transaction(conn -> {
            if (!lockGroup(conn, id, target, type, staff, punish)) return false;
            // 处罚命令失败时还要恢复原追踪。成功后由 finishProcess 清理，判假无需等待命令。
            String clear = punish ? ""
                    : ", " + CLEAR_TRACKING;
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
                // 旧版记录首次续期前补齐领取时间。之后续期只延长有效期。
                update(conn, "UPDATE " + reports + " SET processing_since=COALESCE(processing_since, processing_time), " +
                                "processing_time=?, auto_follow=?" + where,
                        System.currentTimeMillis(), follow == null ? active.isAutoFollow() : follow,
                        staff, active.getReportedUuid(), active.getReportType());
            }
            return true;
        });
    }

    private long lastDisconnect(Connection conn, String id) throws SQLException {
        try (PreparedStatement stmt = prepare(conn, "SELECT disconnected_at FROM " + disconnects +
                " WHERE uuid=? FOR UPDATE", id); ResultSet rs = stmt.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /** 只有代理确认的网络断线才进入这里。一个玩家可以同时是处理人和被举报人。 */
    public void disconnect(UUID player, long disconnectedAt) throws SQLException {
        String id = player.toString();
        transaction(conn -> {
            // 重发、多个子服同时接收、较早的通知后到，均不能影响重连后新领取的举报。
            update(conn, "INSERT INTO " + disconnects + " (uuid, disconnected_at) VALUES (?, 0) " +
                    "ON DUPLICATE KEY UPDATE uuid=uuid", id);
            if (lastDisconnect(conn, id) >= disconnectedAt) return null;
            update(conn, "UPDATE " + disconnects + " SET disconnected_at=? WHERE uuid=?", disconnectedAt, id);
            update(conn, "UPDATE " + reports + " SET " + RELEASE +
                    " WHERE processing_by=? AND status='processing' AND COALESCE(processing_since,processing_time,0)<=?",
                    id, disconnectedAt);
            closeOfflineReports(conn, id, disconnectedAt);
            return null;
        });
    }

    private void closeOfflineReports(Connection conn, String target, long at) throws SQLException {
        String where = " WHERE reported=? AND report_time<=? AND " + PENDING + " AND ban_id IS NULL";
        // 与人工判假保持一致，每种举报类型独立合并、关联主记录并记一条日志。
        Map<String, Integer> groups = new LinkedHashMap<>();
        try (PreparedStatement stmt = prepare(conn, "SELECT id, report_type FROM " + reports + where +
                " ORDER BY id FOR UPDATE", target, at); ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) groups.putIfAbsent(rs.getString("report_type"), rs.getInt("id"));
        }
        for (Map.Entry<String, Integer> group : groups.entrySet()) {
            int primary = group.getValue();
            int changed = update(conn, "UPDATE " + reports + " SET status='fake', " + CLEAR_TRACKING +
                    ", processed_by=?, processed_by_name='系统', processed_time=?, processed_reason_id=?, " +
                    "processed_reason_name='被举报人离线，自动判定为虚假举报', linked_report_id=IF(id=?,NULL,?)" +
                    where + " AND report_type=?", SYSTEM, at, OFFLINE, primary, primary, target, at, group.getKey());
            // 旧配置的类型拼写可能只差大小写，而数据库按同组比较。
            if (changed == 0) continue;
            update(conn, "INSERT INTO " + db.getTablePrefix() + "logs " +
                    "(report_id,staff_uuid,staff_name,action,reporter_uuid,reported_uuid,reason_id,time) " +
                    "SELECT id,?, '系统','fake',reporter,reported,?,? FROM " + reports + " WHERE id=?",
                    SYSTEM, OFFLINE, at, primary);
        }
    }

    /** 已取得处罚权的工单先等执行结果。命令失败时，按期间发生的真实断线决定能否恢复原追踪。 */
    public void rollback(ReportRecord record, String staff) throws SQLException {
        transaction(conn -> {
            String target = record.getReportedUuid();
            long staffLeft = lastDisconnect(conn, staff);
            long targetLeft = lastDisconnect(conn, target);
            long cutoff = System.currentTimeMillis() - LEASE_MS;
            int restored = update(conn, "UPDATE " + reports + " SET " +
                    "processing_by=IF(processing_time>? AND COALESCE(processing_since,processing_time)>?,processing_by,NULL), " +
                    "processing_since=IF(processing_by IS NULL,NULL,processing_since), " +
                    "processing_time=IF(processing_by IS NULL,NULL,processing_time), " +
                    "auto_follow=IF(processing_by IS NULL,FALSE,auto_follow), " +
                    "status=IF(processing_by IS NULL,'pending','processing'), " +
                    "processed_by=NULL, processed_by_name=NULL, processed_time=NULL " +
                    "WHERE reported=? AND (report_type=? OR (reason_id='volunteer' AND report_type='other')) " +
                    "AND processed_by=? AND status='processed' AND processed_time=? AND ban_id IS NULL " +
                    "AND processed_reason_id IS NULL AND linked_report_id IS NULL",
                    cutoff, staffLeft, target, record.getReportType(), staff, record.getProcessedTime());
            if (restored > 0 && targetLeft > 0) closeOfflineReports(conn, target, targetLeft);
            return null;
        });
    }

    public int expire() throws SQLException {
        return db.update("UPDATE " + reports + " SET " + RELEASE +
                " WHERE status='processing' AND (processing_time IS NULL OR processing_time<=?)",
                System.currentTimeMillis() - LEASE_MS);
    }
}
