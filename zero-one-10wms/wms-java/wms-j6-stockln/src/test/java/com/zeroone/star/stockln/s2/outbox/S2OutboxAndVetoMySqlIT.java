package com.zeroone.star.stockln.s2.outbox;

import com.zeroone.star.project.s2.accept.AcceptanceRecordRepository;
import com.zeroone.star.project.s2.accept.AcceptanceRecordRow;
import com.zeroone.star.project.s2.accept.AcceptanceStateGate;
import com.zeroone.star.project.s2.accept.DecisionStatus;
import com.zeroone.star.project.s2.accept.S2AcceptException;
import com.zeroone.star.project.s2.outbox.OutboxEvent;
import com.zeroone.star.project.s2.outbox.OutboxLease;
import com.zeroone.star.project.s2.outbox.OutboxStatus;
import com.zeroone.star.project.s2.outbox.S2ConflictOutboxRepository;
import com.zeroone.star.project.s2.outbox.S2OutboxException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真库验证 Fenced Outbox 的领取/确认/重试/回收协议，以及决策单元的 VETO 硬门闩与乐观锁。
 *
 * <p>用独立 schema {@code s2_outbox_it}，默认不碰开发库；连不上则跳过并保持「未验证」。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S2OutboxAndVetoMySqlIT {

    private static final String IT_SCHEMA = "s2_outbox_it";
    private static final String[] MIGRATIONS = {
            "migrate_s2_acceptance.sql",
            "migrate_s2_conflict_outbox.sql"
    };

    private static final String HOST = System.getProperty("s2.obx.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.obx.it.port", "3306");
    private static final String USER = System.getProperty("s2.obx.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.obx.it.password", "123456");
    private static final String BASE_URL = "jdbc:mysql://" + HOST + ":" + PORT + "/";
    private static final String PARAMS = "?useSSL=false&allowPublicKeyRetrieval=true"
            + "&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private DriverManagerDataSource dataSource;
    private TransactionTemplate transactionTemplate;
    private S2ConflictOutboxRepository outbox;
    private AcceptanceStateGate stateGate;
    private AcceptanceRecordRepository records;

    @BeforeAll
    void setUpSchema() throws Exception {
        assumeTrue(canConnect(), "dev MySQL 不可达，跳过真库用例（保持未验证）");
        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl(), USER, PASSWORD);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        outbox = new S2ConflictOutboxRepository(dataSource);
        stateGate = new AcceptanceStateGate(dataSource);
        records = new AcceptanceRecordRepository(dataSource);
    }

    @BeforeEach
    void cleanTables() throws SQLException {
        execute("DELETE FROM s2_conflict_outbox");
        execute("DELETE FROM wm_s2_acceptance_record");
    }

    @AfterAll
    void tearDown() {
        if (System.getProperty("s2.obx.it.keepSchema") != null || dataSource == null) {
            return;
        }
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        } catch (SQLException e) {
            System.out.println("[IT] 清理夹具库失败（不影响结论）: " + e.getMessage());
        }
    }

    // ---------- 迁移与入队 ----------

    @Test
    @DisplayName("两个迁移件可重复执行，outbox 为 18 列")
    void migrationIsRerunnable() throws SQLException {
        runMigrations();
        runMigrations();
        assertEquals(18, countColumns("s2_conflict_outbox"));
    }

    @Test
    @DisplayName("同一 entityVersion 重复入队只落一行，新版本是另一条事件（复发版本键）")
    void enqueueIsIdempotentPerVersion() {
        assertTrue(outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-1",
                "3", "rule-abc", "g-1", payload("B-06")));
        assertFalse(outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-1",
                "3", "rule-abc", "g-1", payload("B-06")));
        assertEquals(1L, scalar("SELECT COUNT(*) FROM s2_conflict_outbox"));

        assertTrue(outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-1",
                "4", "rule-abc", "g-1", payload("B-06")));
        assertEquals(2L, scalar("SELECT COUNT(*) FROM s2_conflict_outbox"));
        assertEquals("ACCEPTANCE_GRAY:rec-1:3:rule-abc", firstIdempotencyKey());
    }

    // ---------- 租约协议 ----------

    @Test
    @DisplayName("领取后令牌为 1、owner 落地；没有第二条待领事件时返回 null")
    void claimSetsOwnerAndIncrementsToken() {
        outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-2", "1", "r", null, payload("B-06"));

        OutboxLease lease = claimInTx("worker-a", 60);
        assertNotNull(lease);
        assertEquals(1L, lease.fencingToken());
        OutboxEvent event = outbox.load(lease.eventId());
        assertEquals(OutboxStatus.CLAIMED, event.status());
        assertEquals("worker-a", event.claimOwner());
        assertEquals(1L, event.fencingToken());

        assertNull(claimInTx("worker-b", 60));
    }

    @Test
    @DisplayName("ack 必须带当前令牌：旧令牌被拒，当前令牌生效")
    void ackRequiresCurrentFencingToken() {
        outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-3", "1", "r", null, payload("B-06"));
        OutboxLease lease = claimInTx("worker-a", 60);

        assertFalse(outbox.ack(lease.eventId(), lease.fencingToken() - 1));
        assertTrue(outbox.ack(lease.eventId(), lease.fencingToken()));
        assertEquals(OutboxStatus.ACKED, outbox.load(lease.eventId()).status());
        assertNull(outbox.load(lease.eventId()).claimOwner());
    }

    @Test
    @DisplayName("nack 未耗尽回到 PENDING 并推后 next_retry_at；耗尽落 DEAD")
    void nackBacksOffThenDies() {
        outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-4", "1", "r", null, payload("B-06"));
        OutboxLease lease = claimInTx("worker-a", 60);

        assertEquals(OutboxStatus.PENDING,
                outbox.nack(lease.eventId(), lease.fencingToken(), "downstream 500", 30, 3));
        OutboxEvent retry = outbox.load(lease.eventId());
        assertEquals(1, retry.retryCount());
        assertEquals("downstream 500", retry.lastError());
        // 退避未到期，立刻领取应拿不到
        assertNull(claimInTx("worker-b", 60));

        execute("UPDATE s2_conflict_outbox SET next_retry_at = NOW(3) WHERE event_id = '"
                + lease.eventId() + "'");
        OutboxLease second = claimInTx("worker-b", 60);
        assertNotNull(second);
        assertEquals(2L, second.fencingToken());
        assertEquals(OutboxStatus.DEAD,
                outbox.nack(second.eventId(), second.fencingToken(), "again", 30, 2));
    }

    @Test
    @DisplayName("租约过期被回收后，上一任 owner 的迟到 ack 必须被令牌挡下")
    void expiredLeaseRequeuedAndStaleTokenRejected() {
        outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-5", "1", "r", null, payload("B-06"));
        OutboxLease first = claimInTx("slow-worker", -5);
        assertNotNull(first);
        assertEquals(1L, first.fencingToken());

        assertEquals(1, outbox.requeueExpired());
        assertEquals(OutboxStatus.PENDING, outbox.load(first.eventId()).status());

        OutboxLease second = claimInTx("fast-worker", 60);
        assertNotNull(second);
        assertEquals(2L, second.fencingToken());

        assertFalse(outbox.ack(first.eventId(), first.fencingToken()));
        assertTrue(outbox.ack(second.eventId(), second.fencingToken()));
    }

    @Test
    @DisplayName("claimNext 在事务外调用直接拒绝，避免选出与改租之间的竞态窗口")
    void claimOutsideTransactionRejected() {
        outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-6", "1", "r", null, payload("B-06"));
        assertThrows(IllegalStateException.class, () -> outbox.claimNext("worker-x", 60));
    }

    // ---------- VETO 门闩与乐观锁 ----------

    @Test
    @DisplayName("否决后特采落点被锁内拒绝；重复否决幂等；状态落 VETOED_REJECTED")
    void vetoBlocksSpecialAccept() {
        insertRecord("rec-veto", "idem-veto");

        assertTrue(stateGate.veto("rec-veto", "质检不合格", "qc-01"));
        assertFalse(stateGate.veto("rec-veto", "重复提交", "qc-01"));
        assertEquals(DecisionStatus.VETOED_REJECTED, stateGate.lockState("rec-veto").status());
        assertTrue(stateGate.lockState("rec-veto").vetoed());

        S2AcceptException blocked = assertThrows(S2AcceptException.class,
                () -> stateGate.transition("rec-veto", 2, DecisionStatus.SPECIAL_ACCEPTED));
        assertEquals(409, blocked.httpStatus());
        assertEquals("ACCEPTANCE_VETOED", blocked.errorCode());
    }

    @Test
    @DisplayName("非法跃迁与过期版本号都被拒：终态无出边、expectedVersion 必须等于库中版本")
    void transitionRejectsIllegalAndStaleVersion() {
        insertRecord("rec-tx", "idem-tx");

        S2AcceptException stale = assertThrows(S2AcceptException.class,
                () -> stateGate.transition("rec-tx", 99, DecisionStatus.DIRECT_ACCEPTED));
        assertEquals("VERSION_CONFLICT", stale.errorCode());

        assertEquals(2, stateGate.transition("rec-tx", 1, DecisionStatus.DIRECT_ACCEPTED));
        S2AcceptException illegal = assertThrows(S2AcceptException.class,
                () -> stateGate.transition("rec-tx", 2, DecisionStatus.SPECIAL_ACCEPTED));
        assertEquals("INVALID_TRANSITION", illegal.errorCode());
    }

    @Test
    @DisplayName("表缺失时入队与状态门都返 503，而不是吞掉或当成 409")
    void missingTablesReport503() throws SQLException {
        execute("DROP TABLE s2_conflict_outbox");
        execute("DROP TABLE wm_s2_acceptance_record");
        try {
            S2OutboxException outboxError = assertThrows(S2OutboxException.class,
                    () -> outbox.enqueue("ACCEPTANCE_GRAY", "W01", "ACCEPTANCE_UNIT", "rec-7",
                            "1", "r", null, payload("B-06")));
            assertEquals(503, outboxError.httpStatus());

            S2AcceptException gateError = assertThrows(S2AcceptException.class,
                    () -> stateGate.veto("rec-7", "x", "y"));
            assertEquals(503, gateError.httpStatus());
        } finally {
            runMigrations();
        }
    }

    // ---------- 夹具与工具 ----------

    private OutboxLease claimInTx(String owner, int leaseSeconds) {
        return transactionTemplate.execute(status -> outbox.claimNext(owner, leaseSeconds));
    }

    private void insertRecord(String recordId, String idempotencyKey) {
        records.insert(AcceptanceRecordRow.builder()
                .recordId(recordId)
                .idempotencyKey(idempotencyKey)
                .warehouseCode("W01")
                .imNoticeId("notice-1")
                .imNoticeItemId("item-1")
                .cusCode("C01")
                .goodsId("G01")
                .goodsBatch("")
                .proSource("MANUAL")
                .palletId("")
                .goodsUnit("件")
                .baseUnit("件")
                .acceptQty(new BigDecimal("10"))
                .baseAcceptQty(new BigDecimal("10"))
                .ruleCellCode("B-06")
                .zoneResult("HOLD_GRAY")
                .configHash("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .operatorId("op-1")
                .build());
    }

    private static String payload(String ruleCell) {
        return "{\"ruleCell\":\"" + ruleCell + "\",\"decisionUnitId\":\"u-1\"}";
    }

    private String firstIdempotencyKey() {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT idempotency_key FROM s2_conflict_outbox ORDER BY created_at LIMIT 1")) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (SQLException e) {
            System.out.println("[IT] 无法连接 dev MySQL: " + e.getMessage());
            return false;
        }
    }

    private void rebuildSchema() {
        executeOn(BASE_URL + PARAMS, "DROP DATABASE IF EXISTS " + IT_SCHEMA);
        executeOn(BASE_URL + PARAMS, "CREATE DATABASE " + IT_SCHEMA
                + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        runMigrations();
    }

    private void runMigrations() {
        for (String migration : MIGRATIONS) {
            for (String statement : splitStatements(readMigration(migration))) {
                executeOn(schemaUrl(), statement);
            }
        }
    }

    private static String readMigration(String fileName) {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("documents/02、项目需求/数据库/" + fileName);
            if (Files.isRegularFile(candidate)) {
                try {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    throw new IllegalStateException("读迁移件失败: " + candidate, e);
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到迁移件 " + fileName);
    }

    private static List<String> splitStatements(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (String line : script.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        for (String piece : sb.toString().split(";")) {
            if (!piece.trim().isEmpty()) {
                statements.add(piece.trim());
            }
        }
        return statements;
    }

    private String schemaUrl() {
        return "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS;
    }

    private void executeOn(String url, String sql) {
        try (Connection conn = DriverManager.getConnection(url, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行失败: " + sql + " -> " + e.getMessage(), e);
        }
    }

    private void execute(String sql) {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行失败: " + sql, e);
        }
    }

    private int countColumns(String table) {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.COLUMNS"
                             + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setString(1, IT_SCHEMA);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("统计列数失败: " + table, e);
        }
    }

    private long scalar(String sql) {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("查询失败: " + sql, e);
        }
    }
}
