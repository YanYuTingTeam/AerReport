package com.aermini.report.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 处罚播报绑定已抢占的工单，独立通知的 report_id 为 NULL。公告内容始终来自目标服。 */
public final class BanNoticeStore {
    public static final long TTL_MS = 5000L;
    // 仅明确没有关联工单的通知可独立发送。丢失、已回滚或已结案的处罚请求仍须拒绝。
    private static final String VALID_CLAIM = " AND (n.report_id IS NULL OR (r.status='processed' " +
            "AND r.processed_by=n.staff AND r.reported=n.target AND r.processed_time=n.claim_time " +
            "AND r.processed_reason_id IS NULL))";
    private final DatabaseManager db;
    private final String table;
    private final String reports;

    public static final class Notice {
        public final String id, target, name;
        public final long expiresAt;
        public final boolean standalone;
        public final Integer reportId;

        public Notice(String id, String target, String name, long expiresAt) {
            this(id, target, name, expiresAt, false);
        }

        public Notice(String id, String target, String name, long expiresAt, boolean standalone) {
            this(id, target, name, expiresAt, standalone, null);
        }

        public Notice(String id, String target, String name, long expiresAt, Integer reportId) {
            this(id, target, name, expiresAt, reportId == null, reportId);
        }

        private Notice(String id, String target, String name, long expiresAt, boolean standalone, Integer reportId) {
            this.reportId = reportId;
            this.standalone = standalone;
            this.id = id;
            this.target = target;
            this.name = name;
            this.expiresAt = expiresAt;
        }
    }

    public BanNoticeStore(DatabaseManager db) {
        this.db = db;
        table = db.getTablePrefix() + "ban_notices";
        reports = db.getTablePrefix() + "reports";
    }

    public String enqueue(int reportId, String staff, String target, String name) throws SQLException {
        String id = UUID.randomUUID().toString();
        String sql = "INSERT INTO " + table +
                " (id,report_id,staff,target,name,claim_time,expires_at) " +
                "SELECT ?,id,processed_by,reported,?,processed_time,? FROM " + reports +
                " WHERE id=? AND processed_by=? AND reported=? AND status='processed' AND processed_reason_id IS NULL";
        int rows = db.update(sql, id, name, System.currentTimeMillis() + TTL_MS, reportId, staff, target);
        return rows == 1 ? id : null;
    }

    public String enqueueNotify(String name, UUID target, long issuedAt) throws SQLException {
        String id = UUID.randomUUID().toString();
        String sql = "INSERT INTO " + table +
                " (id,report_id,staff,target,name,claim_time,expires_at) ";
        String system = "00000000-0000-0000-0000-000000000000";
        long expiresAt = issuedAt + TTL_MS;
        int rows;
        if (target != null) {
            rows = db.update(sql + "VALUES (?,NULL,?,?,?,?,?)",
                    id, system, target.toString(), name, issuedAt, expiresAt);
        } else {
            // 空服控制台没有可用的代理消息连接。只接受共享在线表中唯一的完整名字，接收服再核验 UUID。
            rows = db.update(sql + "SELECT ?,NULL,?,MIN(uuid),?,?,? FROM " + db.getTablePrefix() +
                    "players WHERE name=? AND is_online=TRUE AND last_online<=? HAVING COUNT(*)=1",
                    id, system, name, issuedAt, expiresAt, name, issuedAt);
        }
        return rows == 1 ? id : null;
    }

    public List<Notice> pending() throws SQLException {
        List<Notice> notices = new ArrayList<>();
        String sql = "SELECT id,target,name,expires_at,report_id FROM " + table +
                " WHERE state='waiting' AND expires_at>?";
        try (Connection conn = db.getConnection(); PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, System.currentTimeMillis());
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    int id = rs.getInt(5);
                    Integer reportId = rs.wasNull() ? null : Integer.valueOf(id);
                    notices.add(new Notice(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4), reportId));
                }
            }
        }
        return notices;
    }

    // 即使目标转服，只有一个子服可取得本次播报权。已回滚或已结案的请求失效。
    public boolean take(String id) throws SQLException {
        return db.update("UPDATE " + table + " n LEFT JOIN " + reports + " r ON r.id=n.report_id " +
                "SET n.state='sending' WHERE n.id=? AND n.state='waiting' AND n.expires_at>?" + VALID_CLAIM +
                " AND (n.report_id IS NOT NULL OR NOT EXISTS (SELECT 1 FROM " + db.getTablePrefix() +
                "disconnects d WHERE d.uuid=n.target AND d.disconnected_at>=n.claim_time))",
                id, System.currentTimeMillis()) == 1;
    }

    public void retry(String id) throws SQLException {
        db.update("UPDATE " + table + " SET state='waiting' WHERE id=? AND state='sending'", id);
    }

    public void finish(String id, boolean sent) throws SQLException {
        db.update("UPDATE " + table + " SET state=? WHERE id=? AND state='sending'", sent ? "sent" : "failed", id);
    }

    public void skip(String id) throws SQLException {
        db.update("UPDATE " + table + " SET state='disabled' WHERE id=? AND report_id IS NULL AND state='sending'", id);
    }

    public String state(String id) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT n.state FROM " + table + " n LEFT JOIN " + reports +
                     " r ON r.id=n.report_id WHERE n.id=?" + VALID_CLAIM)) {
            stmt.setString(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public void remove(String id) throws SQLException {
        db.update("DELETE FROM " + table + " WHERE id=?", id);
    }

    public void cleanExpired() throws SQLException {
        db.update("DELETE FROM " + table + " WHERE expires_at<?", System.currentTimeMillis() - 60_000L);
    }
}
