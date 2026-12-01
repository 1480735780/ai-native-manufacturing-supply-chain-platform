package com.zeroone.star.project.s1.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;

/**
 * <p>
 * 描述：S1 M3 幂等门闩（{@code s1_idempotency_record}）的读写器
 * </p>
 *
 * <p>
 * 实现《S1 代码实施设计文档 v2.3-rc1》§6.3 附录 C 契约 3 的核心协议：
 * </p>
 * <ol>
 *     <li><b>先插后写</b>：先 {@code INSERT} 一行 {@code status='COMMITTED_PENDING_RESP'}
 *     抢占唯一键门闩，再写业务主表，最后把状态改成 {@code SUCCEEDED} 并回填
 *     {@code response_json}。三步在<b>同一个事务</b>里，因此业务回滚时门闩行一起消失，
 *     不会留下「半截门闩」。</li>
 *     <li><b>并发败者被挡在业务写之前</b>：败者的 {@code INSERT} 会阻塞在 InnoDB 的唯一键
 *     行锁上，直到首个事务提交或回滚；提交则败者拿到 1062，回滚则败者自己插入成功。
 *     这保证「同一把幂等键最多一次业务副作用」。</li>
 *     <li><b>回放</b>：拿到 1062 后用 {@code SELECT ... FOR UPDATE} 读回已提交行
 *     （必须是加锁读：MySQL 默认 REPEATABLE READ 下普通快照读看不到对端刚提交的行）。
 *     {@code request_hash} 相同且状态为 {@code SUCCEEDED} → 返回缓存响应（HTTP 200）；
 *     {@code request_hash} 不同 → 422（不可重试）。</li>
 *     <li><b>锁等待超时</b>：MySQL 1205 / 1213 → 409，调用方必须「原键 + 新 jti」退避重试。</li>
 *     <li><b>表不可用</b>：MySQL 1146 / SQLState 42S02 → 503，<b>绝不</b>伪装成「没查到」。</li>
 * </ol>
 *
 * <p>
 * 之所以用原生 JDBC 而不是 {@code JdbcTemplate}：门闩的插入必须与业务写落在
 * <b>同一条连接、同一个事务</b>里。{@code JdbcTemplate} 在非事务场景会另取连接，
 * 那样门闩与业务就分属两个事务，协议直接失效（与
 * {@code S1OpsStateEventWriter} 用原生 JDBC 是同一个理由）。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1IdempotencyGate {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1IdempotencyGate.class);

    /** MySQL 唯一键冲突错误码（ER_DUP_ENTRY）。 */
    private static final int ERROR_DUPLICATE_KEY = 1062;

    /** MySQL 锁等待超时错误码（ER_LOCK_WAIT_TIMEOUT）。 */
    private static final int ERROR_LOCK_WAIT_TIMEOUT = 1205;

    /** MySQL 死锁错误码（ER_LOCK_DEADLOCK）。 */
    private static final int ERROR_DEADLOCK = 1213;

    /** MySQL 表不存在错误码（ER_NO_SUCH_TABLE）。 */
    private static final int ERROR_NO_SUCH_TABLE = 1146;

    /** MySQL 标准 SQLState：表不存在。 */
    private static final String SQLSTATE_NO_SUCH_TABLE = "42S02";

    /** {@code s1_idempotency_failure_log.error_message} 的列宽上限。 */
    private static final int MAX_ERROR_MESSAGE_LENGTH = 512;

    private static final String SQL_INSERT_LATCH =
            "INSERT INTO `s1_idempotency_record` ("
                    + "`idempotency_key`, `service_name`, `endpoint`, `actor_id`,"
                    + " `request_hash`, `status`) VALUES (?, ?, ?, ?, ?, ?)";

    private static final String SQL_SELECT_LATCH =
            "SELECT `status`, `request_hash`, `response_json` FROM `s1_idempotency_record`"
                    + " WHERE `idempotency_key` = ? FOR UPDATE";

    private static final String SQL_COMPLETE_LATCH =
            "UPDATE `s1_idempotency_record` SET `status` = ?, `response_json` = ?,"
                    + " `updated_at` = NOW(3) WHERE `idempotency_key` = ? AND `status` = ?";

    private static final String SQL_MARK_COMPENSATED =
            "UPDATE `s1_idempotency_record` SET `status` = ?, `updated_at` = NOW(3)"
                    + " WHERE `idempotency_key` = ? AND `status` = ?";

    private static final String SQL_INSERT_FAILURE =
            "INSERT INTO `s1_idempotency_failure_log` ("
                    + "`idempotency_key`, `service_name`, `endpoint`, `error_code`,"
                    + " `error_message`, `created_at`) VALUES (?, ?, ?, ?, ?, ?)";

    private static final String SQL_EXISTS_FAILURE =
            "SELECT COUNT(*) FROM `s1_idempotency_failure_log` WHERE `idempotency_key` = ?";

    private final DataSource dataSource;

    public S1IdempotencyGate(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 抢占幂等门闩。
     *
     * @param context 幂等上下文（键、服务名、端点、操作人、请求体哈希）
     * @return {@link S1IdempotencyDecision#proceed()} 表示本次调用负责执行业务写；
     *         {@link S1IdempotencyDecision#replay(String)} 表示同请求体已提交过，
     *         调用方必须原样返回缓存响应
     * @throws S1IdempotencyException 409（锁等待超时 / 在途 / 已补偿 / 终态失败）、
     *                                422（请求体不一致）、503（幂等表不可用）
     */
    public S1IdempotencyDecision acquire(S1IdempotencyContext context) {
        if (context == null) {
            throw new IllegalArgumentException("S1 幂等上下文不能为 null");
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            // 门闩必须与业务写同事务：事务一开，插入失败就没有「半截门闩」可言。
            throw new IllegalStateException("S1 幂等门闩必须在业务事务内抢占");
        }
        assertNoTerminalFailure(context);
        Connection connection = null;
        try {
            connection = DataSourceUtils.getConnection(dataSource);
            try (PreparedStatement statement = connection.prepareStatement(SQL_INSERT_LATCH)) {
                statement.setString(1, context.getIdempotencyKey());
                statement.setString(2, context.getServiceName());
                statement.setString(3, context.getEndpoint());
                statement.setString(4, context.getActorId());
                statement.setString(5, context.getRequestHash());
                statement.setString(6, S1IdempotencyStatus.COMMITTED_PENDING_RESP);
                statement.executeUpdate();
            }
            return S1IdempotencyDecision.proceed();
        } catch (SQLException e) {
            if (isDuplicateKey(e)) {
                LOGGER.debug("[S1Idempotency] 命中幂等唯一键，转入回放判定：key={}",
                        context.getIdempotencyKey());
                return resolveDuplicate(context);
            }
            if (isLockTimeout(e)) {
                throw S1IdempotencyException.conflict("IDEMPOTENCY_LOCK_TIMEOUT",
                        "S1 幂等门闩等待超时，调用方必须原键 + 新 jti 退避重试："
                                + context.getIdempotencyKey());
            }
            if (isTableMissing(e)) {
                throw S1IdempotencyException.unavailable("IDEMPOTENCY_TABLE_UNAVAILABLE",
                        "S1 幂等表不存在或不可读，请先由 DBA 执行 migrate_s1_m3_exec_safety.sql："
                                + e.getMessage());
            }
            throw new S1IdempotencyException(503, "IDEMPOTENCY_IO_ERROR",
                    "S1 幂等门闩写入失败：" + e.getMessage(), e);
        } finally {
            if (connection != null) {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    /**
     * 同一把幂等键此前已经终态失败（{@code s1_idempotency_failure_log} 有行）时拒绝再执行。
     * <p>没有这一条，「终态失败」就只是个标签：失败日志说这笔单子没成，重试却照样把业务做了一遍。
     * 这里让重试直接撞 409，Agent 侧读到 {@code IDEMPOTENCY_TERMINAL_FAILURE} 就知道该人工介入。</p>
     */
    private void assertNoTerminalFailure(S1IdempotencyContext context) {
        Connection connection = null;
        try {
            connection = DataSourceUtils.getConnection(dataSource);
            try (PreparedStatement statement = connection.prepareStatement(SQL_EXISTS_FAILURE)) {
                statement.setString(1, context.getIdempotencyKey());
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next() && resultSet.getInt(1) > 0) {
                        throw S1IdempotencyException.conflict("IDEMPOTENCY_TERMINAL_FAILURE",
                                "S1 幂等键此前已终态失败，不得重放："
                                        + context.getIdempotencyKey());
                    }
                }
            }
        } catch (SQLException e) {
            if (isTableMissing(e)) {
                throw S1IdempotencyException.unavailable("IDEMPOTENCY_TABLE_UNAVAILABLE",
                        "S1 幂等表不存在或不可读，请先由 DBA 执行 migrate_s1_m3_exec_safety.sql："
                                + e.getMessage());
            }
            throw new S1IdempotencyException(503, "IDEMPOTENCY_IO_ERROR",
                    "S1 幂等失败账本查询失败：" + e.getMessage(), e);
        } finally {
            if (connection != null) {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    /**
     * 门闩行已存在时的判定：读回已提交行，比对请求体哈希后决定回放还是拒绝。
     */
    private S1IdempotencyDecision resolveDuplicate(S1IdempotencyContext context) {
        Connection connection = null;
        try {
            connection = DataSourceUtils.getConnection(dataSource);
            try (PreparedStatement statement = connection.prepareStatement(SQL_SELECT_LATCH)) {
                statement.setString(1, context.getIdempotencyKey());
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        // 对端事务回滚后本事务的 INSERT 应当成功；走到这里说明门闩行凭空消失，
                        // 属于基础设施异常，不能当成「没查到」。
                        throw S1IdempotencyException.unavailable("IDEMPOTENCY_RECORD_VANISHED",
                                "S1 幂等门闩行在唯一键冲突后消失，数据状态异常："
                                        + context.getIdempotencyKey());
                    }
                    String status = resultSet.getString("status");
                    String requestHash = resultSet.getString("request_hash");
                    String responseJson = resultSet.getString("response_json");
                    if (!context.getRequestHash().equals(requestHash)) {
                        throw S1IdempotencyException.unprocessable("IDEMPOTENCY_HASH_MISMATCH",
                                "S1 幂等键已存在且请求体不一致，拒绝执行："
                                        + context.getIdempotencyKey());
                    }
                    if (S1IdempotencyStatus.SUCCEEDED.equals(status)) {
                        LOGGER.info("[S1Idempotency] 命中已提交门闩，回放缓存响应：key={}",
                                context.getIdempotencyKey());
                        return S1IdempotencyDecision.replay(responseJson);
                    }
                    if (S1IdempotencyStatus.COMPENSATED.equals(status)) {
                        throw S1IdempotencyException.conflict("IDEMPOTENCY_ALREADY_COMPENSATED",
                                "S1 幂等键对应的正向执行已被补偿，不得重放："
                                        + context.getIdempotencyKey());
                    }
                    throw S1IdempotencyException.conflict("IDEMPOTENCY_IN_FLIGHT",
                            "S1 幂等键处于在途状态，调用方必须原键 + 新 jti 退避重试："
                                    + context.getIdempotencyKey());
                }
            }
        } catch (SQLException e) {
            if (isTableMissing(e)) {
                throw S1IdempotencyException.unavailable("IDEMPOTENCY_TABLE_UNAVAILABLE",
                        "S1 幂等表不存在或不可读，请先由 DBA 执行 migrate_s1_m3_exec_safety.sql："
                                + e.getMessage());
            }
            if (isLockTimeout(e)) {
                throw S1IdempotencyException.conflict("IDEMPOTENCY_LOCK_TIMEOUT",
                        "S1 幂等门闩读取等待超时，调用方必须原键 + 新 jti 退避重试："
                                + context.getIdempotencyKey());
            }
            throw new S1IdempotencyException(503, "IDEMPOTENCY_IO_ERROR",
                    "S1 幂等门闩读取失败：" + e.getMessage(), e);
        } finally {
            if (connection != null) {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    /**
     * 业务写成功后把门闩推进到终态并回填可回放的响应体。
     *
     * @throws IllegalStateException 门闩行不在预期状态（说明事务内被别处改动过，必须回滚）
     */
    public void complete(S1IdempotencyContext context, String responseJson) {
        if (context == null) {
            throw new IllegalArgumentException("S1 幂等上下文不能为 null");
        }
        Connection connection = null;
        try {
            connection = DataSourceUtils.getConnection(dataSource);
            int affected;
            try (PreparedStatement statement = connection.prepareStatement(SQL_COMPLETE_LATCH)) {
                statement.setString(1, S1IdempotencyStatus.SUCCEEDED);
                statement.setString(2, responseJson);
                statement.setString(3, context.getIdempotencyKey());
                statement.setString(4, S1IdempotencyStatus.COMMITTED_PENDING_RESP);
                affected = statement.executeUpdate();
            }
            if (affected != 1) {
                throw new IllegalStateException("S1 幂等门闩行状态异常，无法推进到 SUCCEEDED："
                        + context.getIdempotencyKey());
            }
        } catch (SQLException e) {
            if (isTableMissing(e)) {
                throw S1IdempotencyException.unavailable("IDEMPOTENCY_TABLE_UNAVAILABLE",
                        "S1 幂等表不存在或不可读，请先由 DBA 执行 migrate_s1_m3_exec_safety.sql："
                                + e.getMessage());
            }
            throw new S1IdempotencyException(503, "IDEMPOTENCY_IO_ERROR",
                    "S1 幂等门闩推进失败：" + e.getMessage(), e);
        } finally {
            if (connection != null) {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    /**
     * 把正向幂等行置为已补偿（由补偿事务在<b>同一个事务</b>里调用）。
     *
     * @return 是否确实把一行从 {@code SUCCEEDED} 改成了 {@code COMPENSATED}
     */
    public boolean markCompensated(String forwardIdempotencyKey) {
        if (forwardIdempotencyKey == null || forwardIdempotencyKey.trim().isEmpty()) {
            throw new IllegalArgumentException("S1 补偿缺少正向幂等键");
        }
        Connection connection = null;
        try {
            connection = DataSourceUtils.getConnection(dataSource);
            int affected;
            try (PreparedStatement statement = connection.prepareStatement(SQL_MARK_COMPENSATED)) {
                statement.setString(1, S1IdempotencyStatus.COMPENSATED);
                statement.setString(2, forwardIdempotencyKey.trim());
                statement.setString(3, S1IdempotencyStatus.SUCCEEDED);
                affected = statement.executeUpdate();
            }
            return affected == 1;
        } catch (SQLException e) {
            if (isTableMissing(e)) {
                throw S1IdempotencyException.unavailable("IDEMPOTENCY_TABLE_UNAVAILABLE",
                        "S1 幂等表不存在或不可读，请先由 DBA 执行 migrate_s1_m3_exec_safety.sql："
                                + e.getMessage());
            }
            throw new S1IdempotencyException(503, "IDEMPOTENCY_IO_ERROR",
                    "S1 幂等门闩置为已补偿失败：" + e.getMessage(), e);
        } finally {
            if (connection != null) {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    /**
     * 记录一次不可重试的业务终态失败。
     *
     * <p>这条记录必须<b>独立于业务事务</b>：业务事务回滚后它依然留在库里，
     * 否则「这笔单子到底失败没失败」就查不出来了。只读对账端点同时查
     * {@code s1_idempotency_record} 与本表：前者有行走前者，只有本表有行则报
     * {@code FAILED_TERMINAL}。</p>
     *
     * <p>实现上刻意<b>不使用</b> {@code DataSourceUtils.getConnection}：那会拿到当前事务
     * 绑定的连接，插入会随业务回滚一起消失。这里直接向数据源要一条新连接，
     * 以独立事务落库。</p>
     */
    public void logFailure(S1IdempotencyContext context, String errorCode, String errorMessage) {
        if (context == null) {
            throw new IllegalArgumentException("S1 幂等上下文不能为 null");
        }
        Connection connection = null;
        try {
            connection = dataSource.getConnection();
            try (PreparedStatement statement = connection.prepareStatement(SQL_INSERT_FAILURE)) {
                statement.setString(1, context.getIdempotencyKey());
                statement.setString(2, context.getServiceName());
                statement.setString(3, context.getEndpoint());
                statement.setString(4, truncate(errorCode, 32));
                statement.setString(5, truncate(errorMessage, MAX_ERROR_MESSAGE_LENGTH));
                statement.setTimestamp(6, Timestamp.valueOf(LocalDateTime.now()));
                statement.executeUpdate();
            }
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
            LOGGER.warn("[S1Idempotency] 已记录不可重试失败：key={}, code={}",
                    context.getIdempotencyKey(), errorCode);
        } catch (SQLException e) {
            // 失败账本本身写不进去时不能把原始异常吞掉：原始异常由调用方继续抛出，
            // 这里只额外记一条 ERROR，避免排查时看不到「失败日志也丢了」这个事实。
            LOGGER.error("[S1Idempotency] 幂等失败账本写入失败：key={}",
                    context.getIdempotencyKey(), e);
        } finally {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException e) {
                    LOGGER.warn("[S1Idempotency] 关闭失败账本连接异常", e);
                }
            }
        }
    }

    /**
     * MySQL 唯一键冲突：SQLState 23000 且错误码 1062。
     * <p>不直接依赖驱动异常类型，避免代理层改写异常后失效。</p>
     */
    private boolean isDuplicateKey(SQLException e) {
        if (!"23000".equals(e.getSQLState())) {
            return false;
        }
        if (e.getErrorCode() == ERROR_DUPLICATE_KEY) {
            return true;
        }
        String message = e.getMessage();
        return message != null && message.contains("Duplicate entry");
    }

    private boolean isLockTimeout(SQLException e) {
        return e.getErrorCode() == ERROR_LOCK_WAIT_TIMEOUT
                || e.getErrorCode() == ERROR_DEADLOCK
                || "40001".equals(e.getSQLState());
    }

    private boolean isTableMissing(SQLException e) {
        return e.getErrorCode() == ERROR_NO_SUCH_TABLE
                || SQLSTATE_NO_SUCH_TABLE.equals(e.getSQLState());
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return null;
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
