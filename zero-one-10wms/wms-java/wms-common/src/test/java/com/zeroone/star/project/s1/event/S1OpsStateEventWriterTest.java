package com.zeroone.star.project.s1.event;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：S1 事件写入器四条出路的契约测试
 * </p>
 *
 * <p>
 * 重点不在于「插入 SQL 拼得对不对」，而在于四种结局必须能被区分：
 * WRITTEN / DISABLED / DUPLICATE / DEGRADED，以及「连接已断」时绝不伪造成功。
 * 这些分支一旦串味，要么把降级当成功（丢掉样本却毫无告警），
 * 要么把幂等重复当失败（主业务被无谓回滚）。
 * </p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1OpsStateEventWriterTest {

    private DataSource dataSource;

    private Connection connection;

    private PreparedStatement statement;

    private S1EventProperties properties;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);

        properties = new S1EventProperties();
        properties.setEnabled(true);
        properties.setFailOpen(true);
        properties.setWarehouse("W01");
        properties.setDefaultShift(S1EventType.Shift.DAY);
    }

    @Test
    @DisplayName("开关关闭时直接返回 DISABLED，且不碰数据库")
    void appendReturnsDisabledWithoutTouchingDataSource() {
        properties.setEnabled(false);
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(S1OpsStateEventWriter.Outcome.DISABLED, writer.append(event()));
        verifyNoInteractions(dataSource);
        assertEquals(0L, writer.getDegradedCount());
    }

    @Test
    @DisplayName("正常插入返回 WRITTEN")
    void appendReturnsWritten() throws SQLException {
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(S1OpsStateEventWriter.Outcome.WRITTEN, writer.append(event()));
        verify(statement).executeUpdate();
        assertEquals(0L, writer.getDegradedCount());
    }

    @Test
    @DisplayName("唯一键冲突返回 DUPLICATE，不抛异常也不计降级")
    void appendReturnsDuplicateOnUniqueKey() throws SQLException {
        when(connection.prepareStatement(anyString()))
                .thenThrow(new SQLException("Duplicate entry 'x' for key 'uk_ops_biz_key_hash'", "23000", 1062));
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(S1OpsStateEventWriter.Outcome.DUPLICATE, writer.append(event()));
        assertEquals(0L, writer.getDegradedCount(), "幂等重复不是降级，不能计入降级告警");
    }

    @Test
    @DisplayName("非唯一键写失败且 fail-open 开启时返回 DEGRADED 并计数")
    void appendReturnsDegradedWhenFailOpenEnabled() throws SQLException {
        when(connection.prepareStatement(anyString()))
                .thenThrow(new SQLException("Table 'wm_ops_state_event' doesn't exist", "42S02", 1146));
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(S1OpsStateEventWriter.Outcome.DEGRADED, writer.append(event()));
        assertEquals(1L, writer.getDegradedCount());
    }

    @Test
    @DisplayName("fail-open 关闭时写失败必须上抛，让主事务回滚")
    void appendThrowsWhenFailOpenDisabled() throws SQLException {
        properties.setFailOpen(false);
        when(connection.prepareStatement(anyString()))
                .thenThrow(new SQLException("boom", "42000", 1146));
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertThrows(S1EventWriteException.class, () -> writer.append(event()));
        assertEquals(0L, writer.getDegradedCount());
    }

    @Test
    @DisplayName("事务中回滚 SAVEPOINT 失败（连接已断）必须上抛，绝不伪造成功")
    void appendThrowsWhenSavepointRollbackFails() throws SQLException {
        Savepoint savepoint = mock(Savepoint.class);
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.setSavepoint(anyString())).thenReturn(savepoint);
        when(connection.prepareStatement(anyString()))
                .thenThrow(new SQLException("boom", "42000", 1146));
        doThrow(new SQLException("connection closed")).when(connection).rollback(savepoint);
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertThrows(S1EventWriteException.class, () -> writer.append(event()),
                "连接失效时 fail-open 不得生效");
        assertEquals(0L, writer.getDegradedCount());
    }

    @Test
    @DisplayName("事务中写失败但保存点回滚成功时按 fail-open 降级")
    void appendDegradesInTransactionWhenSavepointRollbackSucceeds() throws SQLException {
        Savepoint savepoint = mock(Savepoint.class);
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.setSavepoint(anyString())).thenReturn(savepoint);
        when(connection.prepareStatement(anyString()))
                .thenThrow(new SQLException("boom", "42000", 1146));
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(S1OpsStateEventWriter.Outcome.DEGRADED, writer.append(event()));
        verify(connection).rollback(savepoint);
        assertEquals(1L, writer.getDegradedCount());
    }

    @Test
    @DisplayName("开关关闭时 nextAttemptSeq 直接返回 1，不发查询")
    void nextAttemptSeqShortCircuitsWhenDisabled() {
        properties.setEnabled(false);
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(1, writer.nextAttemptSeq("W01", S1EventType.EntityType.WM_OM_QM_I, "T-1",
                S1EventType.Stage.TASK_CONFIRM));
        verifyNoInteractions(dataSource);
    }

    @Test
    @DisplayName("开关关闭时 resolveStartSource 返回 NA，保证不进实测工时配对")
    void resolveStartSourceReturnsNaWhenDisabled() {
        properties.setEnabled(false);
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertEquals(S1EventType.StartSource.NA,
                writer.resolveStartSource("W01", S1EventType.EntityType.WM_OM_QM_I, "T-1",
                        S1EventType.Stage.TASK_CONFIRM, 1));
    }

    @Test
    @DisplayName("事件为 null 时显式失败，不被 fail-open 吞掉")
    void appendRejectsNullEvent() throws java.sql.SQLException {
        S1OpsStateEventWriter writer = new S1OpsStateEventWriter(dataSource, properties);

        assertThrows(IllegalArgumentException.class, () -> writer.append(null));
        verify(dataSource, never()).getConnection();
    }

    /**
     * 构造一条自足的事件：attemptSeq 与 startSource 都显式给出，
     * 避免 normalize() 触发查库（单测环境没有真库）。
     */
    private S1OpStateEvent event() {
        return S1OpStateEvent.builder()
                .entityType(S1EventType.EntityType.WM_OM_QM_I)
                .entityId("T-1")
                .stage(S1EventType.Stage.TASK_CONFIRM)
                .action(S1EventType.Action.COMPLETED)
                .attemptSeq(1)
                .startSource(S1EventType.StartSource.EXPLICIT_SCAN)
                .warehouseCode("W01")
                .totalQty(BigDecimal.ONE)
                .build();
    }
}
