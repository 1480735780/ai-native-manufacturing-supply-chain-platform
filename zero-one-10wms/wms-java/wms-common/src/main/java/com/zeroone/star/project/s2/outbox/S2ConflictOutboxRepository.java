package com.zeroone.star.project.s2.outbox;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.UUID;

/**
 * 灰区冲突事件的 Fenced Outbox 仓储（v2.2 §2.6）。
 *
 * <p>协议：</p>
 * <ol>
 *   <li><b>enqueue</b>：业务写与入队同一本地事务；幂等键
 *       {@code {sceneType}:{subjectId}:{entityVersion}:{ruleHash}} 由唯一键兜底，
 *       同一版本重复入队返回 {@code false} 而不是报错；<b>entityVersion 进键</b>，
 *       保证「同一决策单元复发到新版本」是一条新事件；</li>
 *   <li><b>claimNext</b>：必须在事务内调用。先选出到期事件，再带 {@code status='PENDING'} 守卫改租，
 *       每次领取 {@code fencing_token + 1}；</li>
 *   <li><b>ack / nack</b>：必须带本次租约令牌，令牌不符视为「租约已被他人接管」，返回 {@code false}；</li>
 *   <li><b>requeueExpired</b>：把过期未确认的 CLAIMED 放回 PENDING，由下一轮 Reclaimer 调用。</li>
 * </ol>
 *
 * <p>反模式（本类刻意不提供）：按状态直接改 ACKED、按 subject_id 批量改状态、无令牌 ack。</p>
 */
public final class S2ConflictOutboxRepository {

    private final DataSource dataSource;

    public S2ConflictOutboxRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 幂等键：{@code {sceneType}:{subjectId}:{entityVersion}:{ruleHash}}。 */
    public static String idempotencyKey(String sceneType, String subjectId, String entityVersion,
                                        String ruleHash) {
        return sceneType + ":" + subjectId + ":" + entityVersion + ":" + ruleHash;
    }

    /**
     * 入队。同版本重复入队返回 {@code false}（唯一键命中），不抛异常。
     *
     * @return {@code true} 表示本次真的插入了一行
     */
    public boolean enqueue(String sceneType, String warehouseCode, String subjectType,
                           String subjectId, String entityVersion, String ruleHash,
                           String mergeGroupKey, String payloadJson) {
        String sql = "INSERT INTO s2_conflict_outbox"
                + " (event_id, idempotency_key, scene_type, warehouse_code, subject_type, subject_id,"
                + " merge_group_key, payload_json, status, next_retry_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', NOW(3))";
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, newEventId());
            statement.setString(2, idempotencyKey(sceneType, subjectId, entityVersion, ruleHash));
            statement.setString(3, sceneType);
            statement.setString(4, warehouseCode == null ? "W01" : warehouseCode);
            statement.setString(5, subjectType);
            statement.setString(6, subjectId);
            statement.setString(7, mergeGroupKey);
            statement.setString(8, payloadJson);
            statement.executeUpdate();
            return true;
        } catch (SQLException e) {
            if (e.getErrorCode() == 1062 || "23000".equals(e.getSQLState())) {
                return false;
            }
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 领取一条到期事件。
     *
     * @return 租约；没有可领取事件时返回 {@code null}
     * @throws IllegalStateException 调用方未开事务（否则租约与选出结果之间存在竞态窗口）
     */
    public OutboxLease claimNext(String owner, int leaseSeconds) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("claimNext 必须在事务内调用");
        }
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            String eventId = pickPending(connection);
            if (eventId == null) {
                return null;
            }
            long token = claim(connection, eventId, owner, leaseSeconds);
            if (token < 0) {
                return null;
            }
            return new OutboxLease(eventId, owner, token, readClaimUntil(connection, eventId));
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** 确认送达。令牌不符返回 {@code false}。 */
    public boolean ack(String eventId, long fencingToken) {
        String sql = "UPDATE s2_conflict_outbox SET status = 'ACKED', claim_owner = NULL,"
                + " claim_until = NULL, last_error = NULL"
                + " WHERE event_id = ? AND status = 'CLAIMED' AND fencing_token = ?";
        return executeFenced(sql, eventId, fencingToken);
    }

    /**
     * 失败重试：{@code retry_count + 1 >= maxRetry} 时落 {@code DEAD}，否则回 {@code PENDING}
     * 并把 {@code next_retry_at} 推到退避之后。
     *
     * @return 更新后的状态；令牌不符或事件不在 CLAIMED 时返回 {@code null}
     */
    public OutboxStatus nack(String eventId, long fencingToken, String error,
                             int backoffSeconds, int maxRetry) {
        String sql = "UPDATE s2_conflict_outbox SET"
                + " status = CASE WHEN retry_count + 1 >= ? THEN 'DEAD' ELSE 'PENDING' END,"
                + " next_retry_at = CASE WHEN retry_count + 1 >= ? THEN next_retry_at"
                + "   ELSE DATE_ADD(NOW(3), INTERVAL ? SECOND) END,"
                + " last_error = ?, claim_owner = NULL, claim_until = NULL,"
                + " retry_count = retry_count + 1"
                + " WHERE event_id = ? AND status = 'CLAIMED' AND fencing_token = ?";
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, maxRetry);
            statement.setInt(2, maxRetry);
            statement.setInt(3, backoffSeconds);
            statement.setString(4, truncate(error, 512));
            statement.setString(5, eventId);
            statement.setLong(6, fencingToken);
            if (statement.executeUpdate() != 1) {
                return null;
            }
            OutboxEvent event = load(eventId);
            return event == null ? null : event.status();
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 回收过期租约：{@code status='CLAIMED' AND claim_until < NOW()} 回 {@code PENDING}。
     *
     * <p>不递增令牌——令牌只在下一次真正领取时 +1，这样迟到提交仍会被新令牌挡下。</p>
     *
     * @return 被回收的行数
     */
    public int requeueExpired() {
        String sql = "UPDATE s2_conflict_outbox SET status = 'PENDING', claim_owner = NULL,"
                + " claim_until = NULL"
                + " WHERE status = 'CLAIMED' AND claim_until IS NOT NULL AND claim_until < NOW(3)";
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** 读一行（测试与运维排查用）。 */
    public OutboxEvent load(String eventId) {
        String sql = "SELECT event_id, idempotency_key, scene_type, subject_id, status, claim_owner,"
                + " claim_until, fencing_token, retry_count, next_retry_at, last_error"
                + " FROM s2_conflict_outbox WHERE event_id = ?";
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, eventId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new OutboxEvent(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), OutboxStatus.parse(rs.getString(5)), rs.getString(6),
                        rs.getTimestamp(7), rs.getLong(8), rs.getInt(9), rs.getTimestamp(10),
                        rs.getString(11));
            }
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    // ---------- 内部 ----------

    private String pickPending(Connection connection) {
        String sql = "SELECT event_id FROM s2_conflict_outbox"
                + " WHERE status = 'PENDING' AND next_retry_at <= NOW(3)"
                + " ORDER BY created_at LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    private long claim(Connection connection, String eventId, String owner, int leaseSeconds) {
        String sql = "UPDATE s2_conflict_outbox SET status = 'CLAIMED', claim_owner = ?,"
                + " claim_until = DATE_ADD(NOW(3), INTERVAL ? SECOND), fencing_token = fencing_token + 1"
                + " WHERE event_id = ? AND status = 'PENDING'";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, owner);
            statement.setInt(2, leaseSeconds);
            statement.setString(3, eventId);
            if (statement.executeUpdate() != 1) {
                return -1L;
            }
        } catch (SQLException e) {
            throw translate(e);
        }
        String read = "SELECT fencing_token FROM s2_conflict_outbox WHERE event_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(read)) {
            statement.setString(1, eventId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    private Timestamp readClaimUntil(Connection connection, String eventId) {
        String sql = "SELECT claim_until FROM s2_conflict_outbox WHERE event_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, eventId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getTimestamp(1) : null;
            }
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    private boolean executeFenced(String sql, String eventId, long fencingToken) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, eventId);
            statement.setLong(2, fencingToken);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private static String newEventId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private S2OutboxException translate(SQLException e) {
        int code = e.getErrorCode();
        String state = e.getSQLState();
        if (code == 1146 || "42S02".equals(state)) {
            return S2OutboxException.unavailable("OUTBOX_TABLE_UNAVAILABLE",
                    "s2_conflict_outbox 不存在，请先执行 migrate_s2_conflict_outbox.sql");
        }
        if (code == 1205) {
            return S2OutboxException.conflict("OUTBOX_LOCK_TIMEOUT", "Outbox 行锁等待超时");
        }
        if (code == 1213) {
            return S2OutboxException.conflict("OUTBOX_DEADLOCK", "Outbox 检测到死锁，请重试");
        }
        return S2OutboxException.unavailable("OUTBOX_SQL_ERROR",
                "Outbox 读写失败: " + e.getMessage());
    }
}
