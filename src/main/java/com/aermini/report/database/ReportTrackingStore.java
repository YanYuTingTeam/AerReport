package com.aermini.report.database;

import com.aermini.report.events.AutoFollowToggleEvent;
import com.aermini.report.events.ReportResolveEvent;
import com.aermini.report.events.ReportTrackingEndEvent;
import com.aermini.report.events.ReportTrackingEndEvent.Cause;
import com.aermini.report.events.ReportTrackingStartEvent;
import com.aermini.report.models.ReportRecord;
import org.bukkit.event.Event;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** 所有子服共享举报表。锁定的是同一个被举报人、同一种类型的整组待处理记录。 */
public final class ReportTrackingStore {
    public static final long LEASE_MS = 60_000L;
    public static final String DIRECT_CLOSED = "vtn_closed";
    public static final String DIRECT_CLOSED_NAME = "关闭面板，未执行处罚";
    private static final String PENDING = "status IN ('pending','processing')";
    private static final String CLEAR_TRACKING = "processing_by=NULL, processing_time=NULL, processing_since=NULL, auto_follow=FALSE";
    private static final String RELEASE = "status='pending', " + CLEAR_TRACKING;
    private static final String SYSTEM = "00000000-0000-0000-0000-000000000000";
    private static final String OFFLINE = "bungee_disconnect";
    private static final String TRACKING_COLUMNS =
            "id,reported,report_type,processing_by,processing_time,processing_since,auto_follow";
    private static final String CLAIM_WHERE = " WHERE reported=? AND (report_type=? OR (reason_id='volunteer' AND report_type='other')) " +
            "AND processed_by=? AND status='processed' AND processed_time=? AND ban_id IS NULL " +
            "AND processed_reason_id IS NULL AND linked_report_id IS NULL";
    private final Consumer<List<Event>> publish;
    private final DatabaseManager db;
    private final String reports;
    private final String disconnects;

    public ReportTrackingStore(DatabaseManager db) {
        this(db, events -> {});
    }

    public ReportTrackingStore(DatabaseManager db, Consumer<List<Event>> publish) {
        this.publish = publish;
        this.db = db;
        reports = db.getTablePrefix() + "reports";
        disconnects = db.getTablePrefix() + "disconnects";
    }

    private interface Transaction<T> {
        T run(Connection conn, List<Event> events) throws SQLException;
    }

    private <T> T transaction(Transaction<T> work) throws SQLException {
        // 切服时旧服的心跳与新服的操作可能竞争同一批记录。只重试数据库已回滚的死锁。
        for (int attempt = 1; ; attempt++) {
            List<Event> events = new ArrayList<>();
            T result;
            try {
                result = runOnce(work, events);
            } catch (SQLException e) {
                if (attempt >= 3 || (e.getErrorCode() != 1213 && !"40001".equals(e.getSQLState()))) throw e;
                continue;
            }
            // 释放连接后才交给主线程。回滚和死锁重试的临时事件一并丢弃。
            if (!events.isEmpty()) publish.accept(events);
            return result;
        }
    }

    private <T> T runOnce(Transaction<T> work, List<Event> events) throws SQLException {
        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            try {
                T result = work.run(conn, events);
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

    /** 在行锁内保存变更前的追踪者。每个合并组只取最早的追踪记录，与 current 一致。 */
    private static final class Tracking {
        final int id;
        final UUID target, staff;
        final String type;
        final boolean follow;
        final long time, since;

        Tracking(ResultSet rs) throws SQLException {
            id = rs.getInt("id");
            target = UUID.fromString(rs.getString("reported"));
            staff = UUID.fromString(rs.getString("processing_by"));
            type = rs.getString("report_type");
            follow = rs.getBoolean("auto_follow");
            time = rs.getLong("processing_time");
            long started = rs.getLong("processing_since");
            since = rs.wasNull() ? time : started;
        }

        void end(List<Event> events, Cause cause) {
            if (follow) events.add(new AutoFollowToggleEvent(id, target, type, staff, false));
            events.add(new ReportTrackingEndEvent(id, target, type, staff, cause));
        }
    }

    private static void remember(Map<String, Tracking> groups, ResultSet rs) throws SQLException {
        String staff = rs.getString("processing_by");
        if (staff == null) return;
        String key = staff + ":" + rs.getString("reported") + ":" + rs.getString("report_type").toLowerCase(Locale.ROOT);
        if (!groups.containsKey(key)) groups.put(key, new Tracking(rs));
    }

    private Collection<Tracking> tracked(Connection conn, String where, Object... args) throws SQLException {
        Map<String, Tracking> groups = new LinkedHashMap<>();
        String sql = "SELECT " + TRACKING_COLUMNS + " FROM " + reports + where +
                " AND processing_by IS NOT NULL ORDER BY id FOR UPDATE";
        try (PreparedStatement stmt = prepare(conn, sql, args); ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) remember(groups, rs);
        }
        return groups.values();
    }

    private void log(Connection conn, int id, String staff, String name, String action,
                     String reason, long time) throws SQLException {
        update(conn, "INSERT INTO " + db.getTablePrefix() + "logs " +
                "(report_id,staff_uuid,staff_name,action,reporter_uuid,reported_uuid,reason_id,time) " +
                "SELECT id,?,?,?,reporter,reported,?,? FROM " + reports + " WHERE id=?",
                staff, name, action, reason, time, id);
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
                              boolean includeDirect, Map<String, Tracking> previous) throws SQLException {
        String sql = "SELECT " + TRACKING_COLUMNS + ",status FROM " + reports +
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
                if (!includeDirect && type.equalsIgnoreCase(rs.getString("report_type"))) remember(previous, rs);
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
        return transaction((conn, events) -> {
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
            Map<String, Tracking> previous = new LinkedHashMap<>();
            if (!lockGroup(conn, record.getId(), target, type, staff, false, previous)) return null;
            update(conn, "UPDATE " + reports + " SET status='processing', processing_by=?, processing_time=?, " +
                    "processing_since=?, auto_follow=FALSE WHERE reported=? AND report_type=? AND " + PENDING,
                    staff, System.currentTimeMillis(), requestedAt, target, type);
            ReportRecord started = current(conn, staff, true);
            if (started == null) throw new SQLException("领取后未找到追踪记录");
            for (Tracking tracking : previous.values()) tracking.end(events, Cause.EXPIRED);
            events.add(new ReportTrackingStartEvent(started.getId(), UUID.fromString(target),
                    started.getReportType(), UUID.fromString(staff)));
            return started;
        });
    }

    public boolean claim(int id, String target, String type, String staff, String name,
                         boolean punish, long time) throws SQLException {
        return transaction((conn, events) -> {
            Map<String, Tracking> previous = new LinkedHashMap<>();
            if (!lockGroup(conn, id, target, type, staff, punish, previous)) return false;
            // 抢占处罚权是临时状态。保留追踪，只有执行成功并完成结案才通知监听器。
            if (punish) {
                return update(conn, "UPDATE " + reports + " SET status='processed', processed_by=?, processed_by_name=?, processed_time=?" +
                        " WHERE reported=? AND (report_type=? OR (reason_id='volunteer' AND report_type='other')) AND " + PENDING,
                        staff, name, time, target, type) > 0;
            }
            int count = update(conn, "UPDATE " + reports + " SET status='fake', processed_by=?, processed_by_name=?, processed_time=?, " +
                    CLEAR_TRACKING + ", linked_report_id=IF(id=?,NULL,?) WHERE reported=? AND report_type=? AND " + PENDING,
                    staff, name, time, id, id, target, type);
            if (count == 0) return false;
            log(conn, id, staff, name, "fake", "虚假举报", time);
            for (Tracking tracking : previous.values()) tracking.end(events, Cause.RESOLVED);
            events.add(new ReportResolveEvent(id, UUID.fromString(target), type, UUID.fromString(staff), name,
                    ReportResolveEvent.Result.FAKE, count, "fake", "虚假举报", null));
            return true;
        });
    }

    public boolean finishProcess(ReportRecord record, String staff, String staffName,
                                 String reasonId, String reasonName, String banId) throws SQLException {
        return transaction((conn, events) -> {
            int id = record.getId();
            String target = record.getReportedUuid();
            String type = record.getReportType();
            long time = record.getProcessedTime();
            Collection<Tracking> previous = tracked(conn, CLAIM_WHERE, target, type, staff, time);
            // 主记录仅允许完成一次，关联的附属记录必须来自同一轮抢占。
            if (update(conn, "UPDATE " + reports + " SET processed_reason_id=?, processed_reason_name=?, ban_id=?, " +
                            CLEAR_TRACKING + CLAIM_WHERE + " AND id=?",
                    reasonId, reasonName, banId, target, type, staff, time, id) != 1) return false;
            int linked = update(conn, "UPDATE " + reports + " SET linked_report_id=?, " + CLEAR_TRACKING +
                    CLAIM_WHERE + " AND id<>?", id, target, type, staff, time, id);
            log(conn, id, staff, staffName, "process", reasonId, System.currentTimeMillis());
            for (Tracking tracking : previous) tracking.end(events, Cause.RESOLVED);
            events.add(new ReportResolveEvent(id, UUID.fromString(target), type, UUID.fromString(staff), staffName,
                    ReportResolveEvent.Result.PUNISHED, linked + 1, reasonId, reasonName, banId));
            return true;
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
        return transaction((conn, events) -> {
            ReportRecord active = current(conn, staff, true);
            if (active == null || active.getId() != id) return false;
            String where = " WHERE processing_by=? AND status='processing' AND reported=? AND report_type=?";
            if (release) {
                update(conn, "UPDATE " + reports + " SET " + RELEASE + where,
                        staff, active.getReportedUuid(), active.getReportType());
                UUID target = UUID.fromString(active.getReportedUuid());
                UUID owner = UUID.fromString(staff);
                if (active.isAutoFollow()) events.add(new AutoFollowToggleEvent(id, target, active.getReportType(), owner, false));
                events.add(new ReportTrackingEndEvent(id, target, active.getReportType(), owner, Cause.RELEASED));
            } else {
                // 旧版记录首次续期前补齐领取时间。之后续期只延长有效期。
                update(conn, "UPDATE " + reports + " SET processing_since=COALESCE(processing_since, processing_time), " +
                                "processing_time=?, auto_follow=?" + where,
                        System.currentTimeMillis(), follow == null ? active.isAutoFollow() : follow,
                        staff, active.getReportedUuid(), active.getReportType());
                if (follow != null && active.isAutoFollow() != follow) {
                    events.add(new AutoFollowToggleEvent(id, UUID.fromString(active.getReportedUuid()),
                            active.getReportType(), UUID.fromString(staff), follow));
                }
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
        transaction((conn, events) -> {
            // 重发、多个子服同时接收、较早的通知后到，均不能影响重连后新领取的举报。
            update(conn, "INSERT INTO " + disconnects + " (uuid, disconnected_at) VALUES (?, 0) " +
                    "ON DUPLICATE KEY UPDATE uuid=uuid", id);
            if (lastDisconnect(conn, id) >= disconnectedAt) return null;
            update(conn, "UPDATE " + disconnects + " SET disconnected_at=? WHERE uuid=?", disconnectedAt, id);
            releaseMatching(conn, events, Cause.DISCONNECTED,
                    " WHERE processing_by=? AND status='processing' AND COALESCE(processing_since,processing_time,0)<=?",
                    id, disconnectedAt);
            closeOfflineReports(conn, events, id, disconnectedAt);
            return null;
        });
    }

    private void closeOfflineReports(Connection conn, List<Event> events, String target, long at) throws SQLException {
        String where = " WHERE reported=? AND report_time<=? AND " + PENDING + " AND ban_id IS NULL";
        // 与人工判假保持一致，每种举报类型独立合并、关联主记录并记一条日志。
        Map<String, Integer> groups = new LinkedHashMap<>();
        Map<String, Tracking> previous = new LinkedHashMap<>();
        try (PreparedStatement stmt = prepare(conn, "SELECT " + TRACKING_COLUMNS + " FROM " + reports + where +
                " ORDER BY id FOR UPDATE", target, at); ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                groups.putIfAbsent(rs.getString("report_type"), rs.getInt("id"));
                remember(previous, rs);
            }
        }
        String reason = "被举报人离线，自动判定为虚假举报";
        for (Map.Entry<String, Integer> group : groups.entrySet()) {
            int primary = group.getValue();
            int changed = update(conn, "UPDATE " + reports + " SET status='fake', " + CLEAR_TRACKING +
                    ", processed_by=?, processed_by_name='系统', processed_time=?, processed_reason_id=?, " +
                    "processed_reason_name=?, linked_report_id=IF(id=?,NULL,?)" +
                    where + " AND report_type=?", SYSTEM, at, OFFLINE, reason, primary, primary, target, at, group.getKey());
            // 旧配置的类型拼写可能只差大小写，而数据库按同组比较。
            if (changed == 0) continue;
            log(conn, primary, SYSTEM, "系统", "fake", OFFLINE, at);
            for (Tracking tracking : previous.values()) {
                if (tracking.type.equalsIgnoreCase(group.getKey())) tracking.end(events, Cause.RESOLVED);
            }
            events.add(new ReportResolveEvent(primary, UUID.fromString(target), group.getKey(), null, "系统",
                    ReportResolveEvent.Result.OFFLINE_FAKE, changed, OFFLINE, reason, null));
        }
    }

    /** 已取得处罚权的工单先等执行结果。命令失败时，按期间发生的真实断线决定能否恢复原追踪。 */
    public void rollback(ReportRecord record, String staff) throws SQLException {
        rollback(record, staff, false);
    }

    public void rollback(ReportRecord record, String staff, boolean cancelDirect) throws SQLException {
        transaction((conn, events) -> {
            String target = record.getReportedUuid();
            long staffLeft = lastDisconnect(conn, staff);
            long targetLeft = lastDisconnect(conn, target);
            long cutoff = System.currentTimeMillis() - LEASE_MS;
            Collection<Tracking> previous = tracked(conn, CLAIM_WHERE, target, record.getReportType(), staff, record.getProcessedTime());
            // 取消 /vtn 时，本次直接处罚单只留下关窗审计。已有玩家举报和追踪均走正常回滚。
            if (cancelDirect && update(conn, "UPDATE " + reports + " SET processed_reason_id=?, processed_reason_name=?" +
                            CLAIM_WHERE + " AND id=? AND reporter=? AND reason_id='volunteer' AND report_type='other'" +
                            " AND processing_by IS NULL", DIRECT_CLOSED, DIRECT_CLOSED_NAME, target, record.getReportType(),
                    staff, record.getProcessedTime(), record.getId(), staff) == 1) {
                log(conn, record.getId(), staff, record.getProcessedByName(), "close", DIRECT_CLOSED, System.currentTimeMillis());
            }
            int restored = update(conn, "UPDATE " + reports + " SET " +
                    "processing_by=IF(processing_time>? AND COALESCE(processing_since,processing_time)>?,processing_by,NULL), " +
                    "processing_since=IF(processing_by IS NULL,NULL,processing_since), " +
                    "processing_time=IF(processing_by IS NULL,NULL,processing_time), " +
                    "auto_follow=IF(processing_by IS NULL,FALSE,auto_follow), " +
                    "status=IF(processing_by IS NULL,'pending','processing'), " +
                    "processed_by=NULL, processed_by_name=NULL, processed_time=NULL" + CLAIM_WHERE,
                    cutoff, staffLeft, target, record.getReportType(), staff, record.getProcessedTime());
            if (restored > 0) {
                for (Tracking tracking : previous) {
                    if (tracking.since <= staffLeft) tracking.end(events, Cause.DISCONNECTED);
                    else if (tracking.time <= cutoff) tracking.end(events, Cause.EXPIRED);
                }
                if (targetLeft > 0) closeOfflineReports(conn, events, target, targetLeft);
            }
            return null;
        });
    }

    private int releaseMatching(Connection conn, List<Event> events, Cause cause, String where,
                                Object... args) throws SQLException {
        Collection<Tracking> previous = tracked(conn, where, args);
        int released = update(conn, "UPDATE " + reports + " SET " + RELEASE + where, args);
        if (released > 0) {
            for (Tracking tracking : previous) tracking.end(events, cause);
        }
        return released;
    }

    public int expire() throws SQLException {
        return transaction((conn, events) -> releaseMatching(conn, events, Cause.EXPIRED,
                " WHERE status='processing' AND (processing_time IS NULL OR processing_time<=?)",
                System.currentTimeMillis() - LEASE_MS));
    }

    public int reset(boolean full) throws SQLException {
        return transaction((conn, events) -> {
            String where = full ? " WHERE 1=1" : " WHERE ban_id IS NULL AND COALESCE(processed_reason_id,'') <> '" + DIRECT_CLOSED + "'";
            Collection<Tracking> previous = tracked(conn, where);
            int changed = full ? update(conn, "DELETE FROM " + reports)
                    : update(conn, "UPDATE " + reports + " SET " + RELEASE + ", processed_by=NULL, processed_by_name=NULL, " +
                            "processed_time=NULL, processed_reason_id=NULL, processed_reason_name=NULL, " +
                            "ban_id=NULL, linked_report_id=NULL" + where);
            for (Tracking tracking : previous) tracking.end(events, Cause.RESET);
            return changed;
        });
    }
}
