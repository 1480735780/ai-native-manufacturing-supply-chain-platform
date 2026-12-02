package com.zeroone.star.project.s2.idempotency;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;

/**
 * <p>ExecGrant 一次性消费台账。{@code jti} 是自然主键：撞主键就是重放，不做第二次授权。</p>
 *
 * <h3>为什么消费必须和业务同事务</h3>
 * <p>授权令牌的语义是「这张票只能用一次，且用它的那次写必须真的发生」。如果令牌先独立提交、
 * 业务再回滚，票就废了 —— 用户重试会拿到 {@code GRANT_ALREADY_USED}，而实际上什么都没做成。
 * 所以 {@link #consume} 强制要求调用方已在业务事务里，靠主键冲突兜住并发重放：
 * 两个并发请求同时 INSERT 同一个 jti 时，后到的那个会在主键索引上等待，
 * 等第一个提交后立刻拿到 1062 重复键错误，于是它整笔事务回滚 —— 业务写不会发生第二次。</p>
 *
 * <h3>为什么读要双读</h3>
 * <p>S1 的 {@code s1_exec_grant_used} 还在一线使用，历史 jti 需要继续挡重放。
 * {@link #isConsumed} 先查 {@code agent_exec_grant_used}，该表不存在（1146/42S02）时
 * 回落到 {@code s1_exec_grant_used}。切换期两边都读，等 S1 流量迁完再删兜底。</p>
 *
 * @author S2
 * @version 1.0.0
 */
@Component
public class AgentExecGrantLedger {

    private static final String SQL_CONSUME =
            "INSERT INTO agent_exec_grant_used"
                    + " (jti, grant_version, scenario_code, execution_id, action_code,"
                    + "  data_origin, expires_at)"
                    + " VALUES (?, ?, ?, ?, ?, 'REAL', ?)";

    private static final String SQL_SELECT_AGENT = "SELECT 1 FROM agent_exec_grant_used WHERE jti = ?";
    private static final String SQL_SELECT_LEGACY = "SELECT 1 FROM s1_exec_grant_used WHERE jti = ?";

    private final DataSource dataSource;

    public AgentExecGrantLedger(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 消费一张授权令牌。必须在业务事务内调用。
     *
     * @return {@code true} 表示本次消费成功（票是新的）；{@code false} 表示该 jti 已被消费过
     */
    public boolean consume(String jti, String grantVersion, String scenarioCode,
                           String executionId, String actionCode, Timestamp expiresAt) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new AgentIdempotencyException(500, "EXEC_GRANT_TX_REQUIRED",
                    "consume(...) 必须在业务事务内调用，否则令牌消费与业务写无法同生共死");
        }
        if (jti == null || jti.trim().isEmpty()) {
            throw new AgentIdempotencyException(400, "EXEC_GRANT_JTI_REQUIRED", "jti 不能为空");
        }
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement insert = connection.prepareStatement(SQL_CONSUME)) {
            insert.setString(1, jti);
            insert.setString(2, grantVersion);
            insert.setString(3, scenarioCode);
            insert.setString(4, executionId);
            insert.setString(5, actionCode);
            insert.setTimestamp(6, expiresAt);
            insert.executeUpdate();
            return true;
        } catch (SQLException e) {
            if (e.getErrorCode() == 1062 || "23000".equals(e.getSQLState())) {
                return false;
            }
            if (e.getErrorCode() == 1146 || "42S02".equals(e.getSQLState())) {
                throw new AgentIdempotencyException(503, "CAPABILITY_UNAVAILABLE",
                        "授权台账不可用（消费失败）：" + e.getMessage(), e);
            }
            throw new AgentIdempotencyException(500, "EXEC_GRANT_SQL_FAILED",
                    "消费授权令牌失败：" + e.getMessage(), e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** 只读判断：该 jti 是否已被消费（新表优先，缺表回落 S1 旧表）。 */
    public boolean isConsumed(String jti) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            try {
                return exists(connection, SQL_SELECT_AGENT, jti);
            } catch (SQLException missing) {
                if (missing.getErrorCode() != 1146 && !"42S02".equals(missing.getSQLState())) {
                    throw missing;
                }
                return exists(connection, SQL_SELECT_LEGACY, jti);
            }
        } catch (SQLException e) {
            throw new AgentIdempotencyException(500, "EXEC_GRANT_READ_FAILED",
                    "查询授权消费状态失败：" + e.getMessage(), e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private static boolean exists(Connection connection, String sql, String jti) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(sql)) {
            select.setString(1, jti);
            try (ResultSet rs = select.executeQuery()) {
                return rs.next();
            }
        }
    }
}
