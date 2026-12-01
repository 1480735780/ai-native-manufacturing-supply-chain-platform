package com.zeroone.star.project.s1.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>
 * 描述：S1 作业状态事件写入器
 * </p>
 *
 * <p>
 * 这是 M0 阶段最关键的一段代码，正确性要求高于便利性，实现上刻意「笨」：
 * </p>
 * <ol>
 *     <li><b>与主业务共享同一个 JDBC Connection</b>：通过
 *     {@link DataSourceUtils#getConnection(DataSource)} 取连接，事务进行中拿到的就是
 *     事务绑定连接，绝不另开新连接。</li>
 *     <li><b>SAVEPOINT 隔离</b>：主表写入完成后建 {@code SAVEPOINT sp_s1_event} 再写事件。
 *     主事务回滚 → 事件随之消失（零假样本）；只有事件写失败时才回滚到该保存点，
 *     主业务得以继续。</li>
 *     <li><b>唯一键幂等</b>：命中 {@code uk_ops_biz_key_hash} 视为「同一业务事实重复上报」，
 *     静默忽略并返回 false，不抛异常、不影响主事务。</li>
 *     <li><b>fail-open 边界</b>：仅当「连接仍然存活」且回滚保存点成功时，才按配置降级放行；
 *     一旦回滚保存点本身失败（底层连接已断开），则异常上抛，让主事务随断连整体回滚，
 *     <b>绝不伪造已断连事务的成功</b>。</li>
 * </ol>
 *
 * <p>
 * 只用原生 JDBC 而不用 {@code JdbcTemplate} 写插入：非事务场景下
 * {@code JdbcTemplate} 会另取一条连接，那样保存点与插入就不在同一条连接上，
 * SAVEPOINT 语义直接失效。读查询可以走 {@code JdbcTemplate}，因为读不到
 * 保存点一致性不影响幂等判定。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1OpsStateEventWriter {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1OpsStateEventWriter.class);

    /**
     * 降级日志标记：与主业务日志混在一起时可直接 grep 本标记做告警与巡检。
     */
    public static final String DEGRADED_LOG_MARKER = "[S1_EVENT_DEGRADED]";

    /**
     * 追加结果。
     * <p>
     * 为什么不用 boolean：调用方需要区分「开关关闭」「幂等重复」「降级丢弃」三种
     * 「没写进去」的情形。它们的处置完全不同——开关关闭是主动回滚预案，属于正常；
     * 幂等重复是重复上报，属于正常；只有降级丢弃才是需要告警的真实缺口。
     * 压成一个 false 会让排障时分不清状况。
     * </p>
     */
    public enum Outcome {
        /** 已成功落库 */
        WRITTEN,
        /** 被 {@code s1.event.enabled=false} 关闭，按回滚预案跳过 */
        DISABLED,
        /** 命中 {@code uk_ops_biz_key_hash}，同一业务事实重复上报，幂等忽略 */
        DUPLICATE,
        /** 写失败但按 fail-open 降级跳过：主业务成功，该笔作业缺样本，必须告警 */
        DEGRADED
    }

    private static final String SAVEPOINT_NAME = "sp_s1_event";

    private static final int MAX_BIZ_KEY_RAW_LENGTH = 255;

    private static final String SQL_INSERT_EVENT = "INSERT INTO `wm_ops_state_event` ("
            + "`event_id`, `biz_key_hash`, `biz_key_raw`, `warehouse_code`, `stage`, `action`,"
            + " `attempt_seq`, `start_source`, `entity_type`, `entity_id`, `order_id`, `wave_id`,"
            + " `cus_code`, `ocus_code`, `operator_id`, `proxy_by`, `team_code`, `bin_area`,"
            + " `shift_code`, `is_peak_day`, `sku_count`, `cross_zone_count`, `is_oversize`,"
            + " `complexity_bucket`, `total_qty`, `occurred_at`"
            + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String SQL_COUNT_REVERTED = "SELECT COUNT(*) FROM `wm_ops_state_event`"
            + " WHERE `warehouse_code` = ? AND `entity_type` = ? AND `entity_id` = ?"
            + " AND `stage` = ? AND `action` = ?";

    private static final String SQL_LAST_START_SOURCE = "SELECT `start_source` FROM `wm_ops_state_event`"
            + " WHERE `warehouse_code` = ? AND `entity_type` = ? AND `entity_id` = ?"
            + " AND `stage` = ? AND `action` = ? AND `attempt_seq` = ?"
            + " ORDER BY `id` DESC LIMIT 1";

    private final DataSource dataSource;

    private final S1EventProperties properties;

    private final JdbcTemplate jdbcTemplate;

    /** 降级计数：M0 阶段作为告警指标的最小实现，可被运维探针或单测读取观察。 */
    private final AtomicLong degradedCount = new AtomicLong(0L);

    public S1OpsStateEventWriter(DataSource dataSource, S1EventProperties properties) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    /**
     * 追加一条状态事件。
     *
     * @return 追加结果，见 {@link Outcome}
     */
    public Outcome append(S1OpStateEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("S1 事件不能为 null");
        }
        if (!properties.isEnabled()) {
            return Outcome.DISABLED;
        }
        normalize(event);

        String bizKeyHash = S1CanonicalJson.sha256Hex(
                S1CanonicalJson.canonicalize(buildBizKeyMap(event)));
        String bizKeyRaw = truncate(buildBizKeyRaw(event), MAX_BIZ_KEY_RAW_LENGTH);

        Connection connection = null;
        Savepoint savepoint = null;
        boolean transactional = false;
        try {
            connection = DataSourceUtils.getConnection(dataSource);
            transactional = !connection.getAutoCommit();
            if (transactional) {
                savepoint = connection.setSavepoint(SAVEPOINT_NAME);
            }
            try (PreparedStatement statement = connection.prepareStatement(SQL_INSERT_EVENT)) {
                bind(statement, event, bizKeyHash, bizKeyRaw);
                statement.executeUpdate();
            }
            return Outcome.WRITTEN;
        } catch (SQLException e) {
            if (isDuplicateKey(e)) {
                LOGGER.debug("[S1Event] 命中幂等唯一键，忽略重复上报：{}", bizKeyRaw);
                return Outcome.DUPLICATE;
            }
            return handleFailure(connection, savepoint, transactional, bizKeyRaw, e);
        } catch (CannotGetJdbcConnectionException e) {
            // 取不到连接（如连接池耗尽）：主事务此刻同样无法工作，不存在「部分成功」，
            // 因此按普通降级处理即可。
            return handleFailure(connection, null, transactional, bizKeyRaw, e);
        } finally {
            if (connection != null) {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    /**
     * 推导该实体在本工序的尝试序号 = 已 REVERTED 次数 + 1。
     * <p>事件开关关闭时直接返回 1，避免无意义的查库开销。</p>
     */
    public int nextAttemptSeq(String warehouseCode, String entityType, String entityId, String stage) {
        if (!properties.isEnabled()) {
            return 1;
        }
        Integer reverted = jdbcTemplate.queryForObject(SQL_COUNT_REVERTED, Integer.class,
                defaultWarehouse(warehouseCode), entityType, entityId, stage,
                S1EventType.Action.REVERTED);
        return (reverted == null ? 0 : reverted.intValue()) + 1;
    }

    /**
     * 推导作业开始时刻来源：取同实体/工序/attempt 下最近一条 STARTED 事件。
     * <p>取不到说明这一轮没有显式开始动作，返回 {@link S1EventType.StartSource#NA}，
     * 从而保证它不会进入 TBD-1 的实测工时配对。</p>
     */
    public String resolveStartSource(String warehouseCode, String entityType, String entityId,
                                     String stage, int attemptSeq) {
        if (!properties.isEnabled()) {
            return S1EventType.StartSource.NA;
        }
        List<String> sources = jdbcTemplate.queryForList(SQL_LAST_START_SOURCE, String.class,
                defaultWarehouse(warehouseCode), entityType, entityId, stage,
                S1EventType.Action.STARTED, attemptSeq);
        if (sources.isEmpty() || sources.get(0) == null) {
            return S1EventType.StartSource.NA;
        }
        return sources.get(0);
    }

    /**
     * 已发生的降级次数（含唯一键无关的写失败降级）。
     */
    public long getDegradedCount() {
        return degradedCount.get();
    }

    /**
     * 当前是否开启事件流水。
     */
    public boolean isEventEnabled() {
        return properties.isEnabled();
    }

    private Outcome handleFailure(Connection connection, Savepoint savepoint, boolean transactional,
                                  String bizKeyRaw, Exception cause) {
        boolean savepointRolledBack = true;
        if (transactional && savepoint != null && connection != null) {
            try {
                connection.rollback(savepoint);
            } catch (SQLException rollbackError) {
                savepointRolledBack = false;
                LOGGER.error(DEGRADED_LOG_MARKER
                                + " 回滚 SAVEPOINT 失败（连接疑似已断开），主事务将随断连整体回滚：bizKey={}",
                        bizKeyRaw, rollbackError);
            }
        }

        if (!savepointRolledBack) {
            // 连接已失效：绝不伪造成功，直接上抛让主事务整体回滚。
            throw new S1EventWriteException(
                    "S1 事件写入失败且无法回滚 SAVEPOINT，主事务必须整体回滚：" + bizKeyRaw, cause);
        }

        if (!properties.isFailOpen()) {
            throw new S1EventWriteException(
                    "S1 事件写入失败（fail-open 已关闭），主事务回滚：" + bizKeyRaw, cause);
        }

        degradedCount.incrementAndGet();
        registerAfterCommitAlarm(bizKeyRaw, cause);
        return Outcome.DEGRADED;
    }

    /**
     * 降级告警延迟到事务结束后再记录：此刻事务尚未提交，
     * 直接打 ERROR 可能对应一个最终被回滚的事务，会误导排障。
     */
    private void registerAfterCommitAlarm(final String bizKeyRaw, final Exception cause) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            LOGGER.error(DEGRADED_LOG_MARKER + " 无事务上下文，S1 事件写入已跳过：bizKey={}",
                    bizKeyRaw, cause);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                LOGGER.error(DEGRADED_LOG_MARKER
                                + " 主业务已提交，但 S1 事件写入被降级跳过（该笔作业将缺少样本）：bizKey={}",
                        bizKeyRaw, cause);
            }

            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    LOGGER.debug("[S1Event] 主事务未提交(status={})，事件已随主事务回滚：bizKey={}",
                            status, bizKeyRaw);
                }
            }
        });
    }

    private void normalize(S1OpStateEvent event) {
        if (event.getEventId() == null || event.getEventId().isEmpty()) {
            event.setEventId(UUID.randomUUID().toString().replace("-", ""));
        }
        event.setWarehouseCode(defaultWarehouse(event.getWarehouseCode()));
        if (event.getOccurredAt() == null) {
            event.setOccurredAt(LocalDateTime.now());
        }
        if (event.getShiftCode() == null || event.getShiftCode().isEmpty()) {
            event.setShiftCode(properties.getDefaultShift());
        }
        if (event.getIsPeakDay() == null) {
            event.setIsPeakDay(0);
        }
        if (event.getSkuCount() == null) {
            event.setSkuCount(1);
        }
        if (event.getCrossZoneCount() == null) {
            event.setCrossZoneCount(1);
        }
        if (event.getIsOversize() == null) {
            event.setIsOversize(0);
        }
        if (event.getComplexityBucket() == null || event.getComplexityBucket().isEmpty()) {
            event.setComplexityBucket(S1EventType.Complexity.NORMAL);
        }
        if (event.getTotalQty() == null) {
            event.setTotalQty(BigDecimal.ZERO);
        }
        if (event.getAttemptSeq() == null || event.getAttemptSeq().intValue() < 1) {
            event.setAttemptSeq(nextAttemptSeq(event.getWarehouseCode(), event.getEntityType(),
                    event.getEntityId(), event.getStage()));
        }
        if (event.getStartSource() == null || event.getStartSource().isEmpty()) {
            event.setStartSource(resolveStartSource(event.getWarehouseCode(), event.getEntityType(),
                    event.getEntityId(), event.getStage(), event.getAttemptSeq().intValue()));
        }
    }

    private Map<String, Object> buildBizKeyMap(S1OpStateEvent event) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("wh", event.getWarehouseCode());
        key.put("entity_type", event.getEntityType());
        key.put("entity_id", event.getEntityId());
        key.put("stage", event.getStage());
        key.put("action", event.getAction());
        key.put("attempt_seq", event.getAttemptSeq());
        key.put("biz_seq", event.getBizSeq() == null ? "" : event.getBizSeq());
        return key;
    }

    private String buildBizKeyRaw(S1OpStateEvent event) {
        return event.getWarehouseCode()
                + '|' + event.getEntityType()
                + '|' + event.getEntityId()
                + '|' + event.getStage()
                + '|' + event.getAction()
                + '|' + event.getAttemptSeq()
                + '|' + (event.getBizSeq() == null ? "" : event.getBizSeq());
    }

    private void bind(PreparedStatement statement, S1OpStateEvent event,
                      String bizKeyHash, String bizKeyRaw) throws SQLException {
        int index = 1;
        statement.setString(index++, event.getEventId());
        statement.setString(index++, bizKeyHash);
        statement.setString(index++, bizKeyRaw);
        statement.setString(index++, event.getWarehouseCode());
        statement.setString(index++, event.getStage());
        statement.setString(index++, event.getAction());
        statement.setInt(index++, event.getAttemptSeq().intValue());
        statement.setString(index++, event.getStartSource());
        statement.setString(index++, event.getEntityType());
        statement.setString(index++, event.getEntityId());
        statement.setString(index++, event.getOrderId());
        statement.setString(index++, event.getWaveId());
        statement.setString(index++, event.getCusCode());
        statement.setString(index++, event.getOcusCode());
        statement.setString(index++, event.getOperatorId());
        statement.setString(index++, event.getProxyBy());
        statement.setString(index++, event.getTeamCode());
        statement.setString(index++, event.getBinArea());
        statement.setString(index++, event.getShiftCode());
        statement.setInt(index++, event.getIsPeakDay().intValue());
        statement.setInt(index++, event.getSkuCount().intValue());
        statement.setInt(index++, event.getCrossZoneCount().intValue());
        statement.setInt(index++, event.getIsOversize().intValue());
        statement.setString(index++, event.getComplexityBucket());
        statement.setBigDecimal(index++, event.getTotalQty());
        statement.setTimestamp(index, Timestamp.valueOf(event.getOccurredAt()));
    }

    /**
     * MySQL 唯一键冲突：SQLState 23000 且错误码 1062（ER_DUP_ENTRY）。
     * <p>不直接依赖驱动异常类型，避免 tokenized 场景或代理层改写异常后失效。</p>
     */
    private boolean isDuplicateKey(SQLException e) {
        if (!"23000".equals(e.getSQLState())) {
            return false;
        }
        if (e.getErrorCode() == 1062) {
            return true;
        }
        String message = e.getMessage();
        return message != null && message.contains("Duplicate entry");
    }

    private String defaultWarehouse(String warehouseCode) {
        if (warehouseCode != null && !warehouseCode.isEmpty()) {
            return warehouseCode;
        }
        String configured = properties.getWarehouse();
        return (configured == null || configured.isEmpty()) ? "W01" : configured;
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return null;
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
