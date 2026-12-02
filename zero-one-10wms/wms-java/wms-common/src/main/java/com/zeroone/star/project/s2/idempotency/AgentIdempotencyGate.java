package com.zeroone.star.project.s2.idempotency;

import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * <p>S2 三阶段幂等门闩。与 S1 的「同事务先插后写」不同，这里的第一阶段必须自己开事务。</p>
 *
 * <h3>为什么必须是三阶段</h3>
 * <pre>
 * Phase 1  REQUIRES_NEW   插入 status=IN_PROGRESS 并提交   ← 关键：行必须活过业务回滚
 * Phase 2  业务事务内      业务写 + status=SUCCEEDED + response_json 同事务提交
 * Phase 3  仅业务回滚后    带 status='IN_PROGRESS' 守卫置 FAILED，并写失败明细
 * </pre>
 * <p>如果像 S1 那样把占位行和业务写放同一个事务里，业务一失败占位行就跟着消失，
 * 「第一次请求崩在中间、第二次请求重试」这一整类场景就没法区分「没做过」和「做过但结果丢了」。
 * 把占位行独立提交出去之后，重复请求一定能看见它，从而得到确定的答复：
 * 要么重放已完成的结果，要么明确告知仍在途/已失败，而不是再执行一遍业务。</p>
 *
 * <h3>为什么不注入 PlatformTransactionManager</h3>
 * <p>方法内部只为一个动作开新事务（占位、置失败、回收 Stale），用的是一条独立的
 * {@link DataSourceTransactionManager}。它与业务事务共用同一个 DataSource，
 * Spring 的挂起/恢复按 DataSource 记账，所以 {@code REQUIRES_NEW} 的语义完整成立；
 * 同时又避免了「上下文里有多个事务管理器时构造注入歧义」这类与门闩无关的装配问题。</p>
 *
 * <h3>失败语义</h3>
 * <p>表缺失（1146 / 42S02）抛 {@code 503 CAPABILITY_UNAVAILABLE}：这是能力不可用，
 * 调用方应该退避重试，而不是当作「这个键不存在」继续执行 —— 那会造成重复过账。
 * 其余 SQL 异常一律包 500，宁可挡住，也不要在门闩失效时放行业务。</p>
 *
 * @author S2
 * @version 1.0.0
 */
@Component
public class AgentIdempotencyGate {

    /** 占位超过这个时长仍未完成，视为进程已崩，由 {@link #reapStale} 回收。 */
    public static final Duration DEFAULT_STALE_THRESHOLD = Duration.ofMinutes(30);
    /** 单次回收上限，避免长事务锁住整张表。 */
    public static final int MAX_STALE_BATCH = 200;

    static final int HTTP_UNPROCESSABLE = 422;
    static final int HTTP_CONFLICT = 409;
    static final int HTTP_SERVICE_UNAVAILABLE = 503;

    private static final String SQL_INSERT =
            "INSERT INTO agent_idempotency_record"
                    + " (scenario_code, idempotency_key, command_name, request_hash,"
                    + "  status, data_origin, expires_at)"
                    + " VALUES (?, ?, ?, ?, ?, 'REAL', ?)";

    private static final String SQL_SELECT_FOR_UPDATE =
            "SELECT command_name, request_hash, status, http_status, response_json,"
                    + "       TIMESTAMPDIFF(SECOND, updated_at, NOW(3)) AS age_seconds"
                    + "  FROM agent_idempotency_record"
                    + " WHERE scenario_code = ? AND idempotency_key = ?"
                    + "   FOR UPDATE";

    private static final String SQL_MARK_TIMEOUT =
            "UPDATE agent_idempotency_record"
                    + "   SET status = ?, error_code = ?, updated_at = CURRENT_TIMESTAMP(3)"
                    + " WHERE scenario_code = ? AND idempotency_key = ?"
                    + "   AND status = ?";

    private static final String SQL_COMPLETE =
            "UPDATE agent_idempotency_record"
                    + "   SET status = ?, http_status = ?, response_json = ?,"
                    + "       updated_at = CURRENT_TIMESTAMP(3)"
                    + " WHERE scenario_code = ? AND idempotency_key = ?"
                    + "   AND status = ?";

    private static final String SQL_FAIL =
            "UPDATE agent_idempotency_record"
                    + "   SET status = ?, error_code = ?, updated_at = CURRENT_TIMESTAMP(3)"
                    + " WHERE scenario_code = ? AND idempotency_key = ?"
                    + "   AND status = ?";

    private static final String SQL_INSERT_FAILURE_LOG =
            "INSERT INTO agent_idempotency_failure_log"
                    + " (scenario_code, idempotency_key, command_name, request_hash,"
                    + "  error_code, error_message, data_origin)"
                    + " VALUES (?, ?, ?, ?, ?, ?, 'REAL')";

    private static final String SQL_SELECT_STALE =
            "SELECT scenario_code, idempotency_key, command_name, request_hash"
                    + "  FROM agent_idempotency_record"
                    + " WHERE status = ? AND updated_at < ?"
                    + " ORDER BY updated_at"
                    + " LIMIT ?";

    private final DataSource dataSource;
    private final TransactionTemplate newTransaction;

    public AgentIdempotencyGate(DataSource dataSource) {
        this.dataSource = dataSource;
        this.newTransaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // --------------------------------------------------------------- Phase 1

    /**
     * Phase 1：独立事务占位。
     *
     * @return {@code PROCEED} 表示拿到了执行权；{@code REPLAY} 表示已有成功结果可直接返回；
     *         {@code CONFLICT} 表示同键在途/终态/异体，调用方不得执行业务。
     */
    public AgentIdempotencyDecision begin(AgentIdempotencyCommand command) {
        AgentIdempotencyDecision decision = newTransaction.execute(status -> insertOrResolve(command));
        if (decision == null) {
            throw new AgentIdempotencyException(500, "IDEMPOTENCY_TX_EMPTY",
                    "占位事务没有返回判定结果");
        }
        return decision;
    }

    private AgentIdempotencyDecision insertOrResolve(AgentIdempotencyCommand command) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            try (PreparedStatement insert = connection.prepareStatement(SQL_INSERT)) {
                insert.setString(1, command.getScenarioCode());
                insert.setString(2, command.getIdempotencyKey());
                insert.setString(3, command.getCommandName());
                insert.setString(4, command.getRequestHash());
                insert.setString(5, AgentIdempotencyStatus.IN_PROGRESS);
                insert.setTimestamp(6, Timestamp.valueOf(
                        LocalDateTime.now().plusDays(command.getTtlDays())));
                insert.executeUpdate();
                return AgentIdempotencyDecision.proceed();
            } catch (SQLException duplicate) {
                if (!isDuplicateKey(duplicate)) {
                    throw translate(duplicate, "占位插入失败");
                }
                return resolveExisting(connection, command);
            }
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 同键已存在：在同一个新事务里 {@code FOR UPDATE} 锁住它再判定。
     *
     * <p>锁是必要的 —— 两个并发重复请求会同时撞主键，只有一个能先读到行，
     * 另一个等它提交后再读，否则两边可能都读到「未完成」而各自放行。</p>
     */
    private AgentIdempotencyDecision resolveExisting(Connection connection,
                                                     AgentIdempotencyCommand command) {
        try (PreparedStatement select = connection.prepareStatement(SQL_SELECT_FOR_UPDATE)) {
            select.setString(1, command.getScenarioCode());
            select.setString(2, command.getIdempotencyKey());
            try (ResultSet rs = select.executeQuery()) {
                if (!rs.next()) {
                    throw new AgentIdempotencyException(500, "IDEMPOTENCY_ROW_VANISHED",
                            "主键冲突却查不到占位行，说明台账正被并发删除");
                }
                String storedHash = rs.getString("request_hash");
                String status = rs.getString("status");
                int httpStatus = rs.getInt("http_status");
                String responseJson = rs.getString("response_json");
                long ageSeconds = rs.getLong("age_seconds");

                if (!command.getRequestHash().equalsIgnoreCase(storedHash)) {
                    return AgentIdempotencyDecision.conflict(HTTP_UNPROCESSABLE,
                            AgentIdempotencyStatus.ERR_KEY_REUSED, status);
                }
                if (AgentIdempotencyStatus.SUCCEEDED.equals(status)) {
                    return AgentIdempotencyDecision.replay(
                            httpStatus > 0 ? httpStatus : 200, responseJson);
                }
                if (AgentIdempotencyStatus.IN_PROGRESS.equals(status)) {
                    if (ageSeconds >= DEFAULT_STALE_THRESHOLD.getSeconds()) {
                        // 已经是「进程崩了」的那一类：就地回收，让调用方拿到确定答复，
                        // 不必等 1 分钟一次的扫描任务。
                        markTimedOut(connection, command, status);
                        return AgentIdempotencyDecision.conflict(HTTP_CONFLICT,
                                AgentIdempotencyStatus.ERR_FAILED_TIMEOUT,
                                AgentIdempotencyStatus.FAILED_TIMEOUT);
                    }
                    return AgentIdempotencyDecision.conflict(HTTP_CONFLICT,
                            AgentIdempotencyStatus.ERR_IN_PROGRESS, status);
                }
                if (AgentIdempotencyStatus.FAILED_TIMEOUT.equals(status)) {
                    return AgentIdempotencyDecision.conflict(HTTP_CONFLICT,
                            AgentIdempotencyStatus.ERR_FAILED_TIMEOUT, status);
                }
                return AgentIdempotencyDecision.conflict(HTTP_CONFLICT,
                        AgentIdempotencyStatus.ERR_TERMINAL_FAILURE, status);
            }
        } catch (SQLException e) {
            throw translate(e, "读取占位行失败");
        }
    }

    // --------------------------------------------------------------- Phase 2

    /**
     * Phase 2：在业务事务内把占位行置为 SUCCEEDED，并把响应快照一起提交。
     *
     * <p>必须在真实事务内调用：业务写与这条 UPDATE 要么一起提交要么一起回滚，
     * 否则会出现「台账说成功、业务没落库」这种最坏情况。</p>
     *
     * @param httpStatus 成功时的 HTTP 状态码，重放时原样返回
     * @param responseJson 响应体快照，重放时原样返回；可为 null（只回状态码）
     */
    public void complete(AgentIdempotencyCommand command, int httpStatus, String responseJson) {
        assertInTransaction("complete");
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement update = connection.prepareStatement(SQL_COMPLETE)) {
            update.setString(1, AgentIdempotencyStatus.SUCCEEDED);
            update.setInt(2, httpStatus);
            update.setString(3, responseJson);
            update.setString(4, command.getScenarioCode());
            update.setString(5, command.getIdempotencyKey());
            update.setString(6, AgentIdempotencyStatus.IN_PROGRESS);
            int affected = update.executeUpdate();
            if (affected != 1) {
                throw new AgentIdempotencyException(500, "IDEMPOTENCY_STATE_BROKEN",
                        "完成占位行时影响行数为 " + affected + "，期望 1（键="
                                + command.getIdempotencyKey() + "）");
            }
        } catch (SQLException e) {
            throw translate(e, "置成功状态失败");
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    // --------------------------------------------------------------- Phase 3

    /**
     * Phase 3：业务已回滚，把占位行置为 FAILED 并写失败明细。
     *
     * <p>守卫条件是 {@code status='IN_PROGRESS'}：如果这期间 Stale 扫描已经把它回收成
     * FAILED_TIMEOUT，这里就不会覆盖 —— 保留「被回收」这一更严重的语义，
     * 因为 FAILED_TIMEOUT 意味着结果未知，而 FAILED 意味着确定没做，两者不能互换。</p>
     *
     * <p>本方法自己开新事务：调用它的时候业务事务通常已经标记为回滚，不能再用它。</p>
     */
    public void markFailed(AgentIdempotencyCommand command, String errorCode, String errorMessage) {
        newTransaction.executeWithoutResult(status -> {
            Connection connection = DataSourceUtils.getConnection(dataSource);
            try {
                try (PreparedStatement update = connection.prepareStatement(SQL_FAIL)) {
                    update.setString(1, AgentIdempotencyStatus.FAILED);
                    update.setString(2, errorCode);
                    update.setString(3, command.getScenarioCode());
                    update.setString(4, command.getIdempotencyKey());
                    update.setString(5, AgentIdempotencyStatus.IN_PROGRESS);
                    update.executeUpdate();
                }
                try (PreparedStatement log = connection.prepareStatement(SQL_INSERT_FAILURE_LOG)) {
                    log.setString(1, command.getScenarioCode());
                    log.setString(2, command.getIdempotencyKey());
                    log.setString(3, command.getCommandName());
                    log.setString(4, command.getRequestHash());
                    log.setString(5, errorCode);
                    log.setString(6, truncate(errorMessage, 512));
                    log.executeUpdate();
                }
            } catch (SQLException e) {
                throw translate(e, "置失败状态失败");
            } finally {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        });
    }

    // --------------------------------------------------------------- Stale 回收

    /**
     * 回收超时未完成的占位行。由调度任务每分钟调一次。
     *
     * @return 实际回收行数
     */
    public int reapStale(Duration threshold, int limit) {
        Duration effective = threshold == null ? DEFAULT_STALE_THRESHOLD : threshold;
        int batch = limit <= 0 ? MAX_STALE_BATCH : Math.min(limit, MAX_STALE_BATCH);
        Timestamp cutoff = Timestamp.valueOf(LocalDateTime.now().minus(effective));
        Integer reaped = newTransaction.execute(status -> reap(cutoff, batch));
        return reaped == null ? 0 : reaped;
    }

    public int reapStale() {
        return reapStale(DEFAULT_STALE_THRESHOLD, MAX_STALE_BATCH);
    }

    private int reap(Timestamp cutoff, int batch) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        int reaped = 0;
        try {
            List<String[]> stale = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement(SQL_SELECT_STALE)) {
                select.setString(1, AgentIdempotencyStatus.IN_PROGRESS);
                select.setTimestamp(2, cutoff);
                select.setInt(3, batch);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        stale.add(new String[]{rs.getString(1), rs.getString(2),
                                rs.getString(3), rs.getString(4)});
                    }
                }
            }
            for (String[] row : stale) {
                try (PreparedStatement update = connection.prepareStatement(SQL_MARK_TIMEOUT)) {
                    update.setString(1, AgentIdempotencyStatus.FAILED_TIMEOUT);
                    update.setString(2, AgentIdempotencyStatus.ERR_STALE_TIMEOUT);
                    update.setString(3, row[0]);
                    update.setString(4, row[1]);
                    update.setString(5, AgentIdempotencyStatus.IN_PROGRESS);
                    if (update.executeUpdate() != 1) {
                        continue; // 期间被业务自己完成了，跳过
                    }
                }
                try (PreparedStatement log = connection.prepareStatement(SQL_INSERT_FAILURE_LOG)) {
                    log.setString(1, row[0]);
                    log.setString(2, row[1]);
                    log.setString(3, row[2]);
                    log.setString(4, row[3]);
                    log.setString(5, AgentIdempotencyStatus.ERR_STALE_TIMEOUT);
                    log.setString(6, "占位超过 " + cutoff + " 仍未完成，已回收为 FAILED_TIMEOUT");
                    log.executeUpdate();
                }
                reaped++;
            }
            return reaped;
        } catch (SQLException e) {
            throw translate(e, "回收 Stale 占位行失败");
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private void markTimedOut(Connection connection, AgentIdempotencyCommand command, String expectedStatus) {
        try (PreparedStatement update = connection.prepareStatement(SQL_MARK_TIMEOUT)) {
            update.setString(1, AgentIdempotencyStatus.FAILED_TIMEOUT);
            update.setString(2, AgentIdempotencyStatus.ERR_STALE_TIMEOUT);
            update.setString(3, command.getScenarioCode());
            update.setString(4, command.getIdempotencyKey());
            update.setString(5, expectedStatus);
            update.executeUpdate();
        } catch (SQLException e) {
            throw translate(e, "就地回收超时占位行失败");
        }
    }

    // --------------------------------------------------------------- 杂项

    private void assertInTransaction(String action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new AgentIdempotencyException(500, "IDEMPOTENCY_TX_REQUIRED",
                    action + "(...) 必须在业务事务内调用，否则台账与业务无法同生共死");
        }
    }

    private static boolean isDuplicateKey(SQLException e) {
        return e.getErrorCode() == 1062 || "23000".equals(e.getSQLState());
    }

    private static boolean isTableMissing(SQLException e) {
        return e.getErrorCode() == 1146 || "42S02".equals(e.getSQLState());
    }

    private RuntimeException translate(SQLException e, String action) {
        if (isTableMissing(e)) {
            return new AgentIdempotencyException(HTTP_SERVICE_UNAVAILABLE, "CAPABILITY_UNAVAILABLE",
                    "幂等台账不可用（" + action + "）：" + e.getMessage(), e);
        }
        return new AgentIdempotencyException(500, "IDEMPOTENCY_SQL_FAILED",
                action + "：" + e.getMessage(), e);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
