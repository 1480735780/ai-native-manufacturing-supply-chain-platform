package com.zeroone.star.stockln.s2.reloc;

import com.zeroone.star.project.s2.reloc.ReconcileStatus;
import com.zeroone.star.project.s2.reloc.RelocationDraftCommand;
import com.zeroone.star.project.s2.reloc.RelocationDraftRow;
import com.zeroone.star.project.s2.reloc.RelocationStatus;
import com.zeroone.star.project.s2.reloc.S2RelocException;
import com.zeroone.star.project.s2.reloc.S2RelocationDraftRepository;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真库验证 {@code wm_s2_relocation_draft} 的幂等建单、版本守卫与状态机。
 *
 * <p>独立 schema {@code s2_reloc_it}；连不上自动跳过并保持「未验证」。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S2RelocationDraftMySqlIT {

    private static final String IT_SCHEMA = "s2_reloc_it";
    private static final String MIGRATION = "migrate_s2_relocation_draft.sql";

    private static final String HOST = System.getProperty("s2.reloc.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.reloc.it.port", "3306");
    private static final String USER = System.getProperty("s2.reloc.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.reloc.it.password", "123456");
    private static final String BASE_URL = "jdbc:mysql://" + HOST + ":" + PORT + "/";
    private static final String PARAMS = "?useSSL=false&allowPublicKeyRetrieval=true"
            + "&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private DriverManagerDataSource dataSource;
    private TransactionTemplate transactionTemplate;
    private S2RelocationDraftRepository repository;

    @BeforeAll
    void setUpSchema() throws Exception {
        assumeTrue(canConnect(), "dev MySQL 不可达，跳过真库用例（保持未验证）");
        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl(), USER, PASSWORD);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        repository = new S2RelocationDraftRepository(dataSource);
    }

    @BeforeEach
    void cleanTable() throws SQLException {
        execute("DELETE FROM wm_s2_relocation_draft");
    }

    @AfterAll
    void tearDown() {
        if (System.getProperty("s2.reloc.it.keepSchema") != null || dataSource == null) {
            return;
        }
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        } catch (SQLException e) {
            System.out.println("[IT] 清理夹具库失败（不影响结论）: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("迁移件可重复执行：22 列、uk_reloc_corr 单列唯一、任务状态索引两列")
    void migrationIsRerunnable() throws SQLException {
        runMigration();
        runMigration();
        assertEquals(22, countColumns("wm_s2_relocation_draft"));
        assertEquals(1L, scalar("SELECT COUNT(*) FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA = '" + IT_SCHEMA + "' AND TABLE_NAME = 'wm_s2_relocation_draft'"
                + " AND INDEX_NAME = 'uk_reloc_corr' AND NON_UNIQUE = 0"));
        assertEquals(2L, scalar("SELECT COUNT(*) FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA = '" + IT_SCHEMA + "' AND TABLE_NAME = 'wm_s2_relocation_draft'"
                + " AND INDEX_NAME = 'idx_reloc_task_sta'"));
    }

    @Test
    @DisplayName("同一 correlation 重复建单回读同一个 draft_id，库里只有一行")
    void prepareIsIdempotentPerCorrelation() throws SQLException {
        String first = inTx(() -> repository.prepare(command("d-1", "corr-1").build()));
        String second = inTx(() -> repository.prepare(
                command("d-2", "corr-1").putawayTaskId("t-other").build()));

        assertEquals("d-1", first);
        assertEquals("d-1", second);
        assertEquals(1L, scalar("SELECT COUNT(*) FROM wm_s2_relocation_draft"));

        RelocationDraftRow row = inTx(() -> repository.load("d-1"));
        assertEquals(RelocationStatus.PREPARED.name(), row.getStatus());
        assertEquals(ReconcileStatus.PENDING.name(), row.getReconcileStatus());
        assertEquals(1, row.getVersion());
        assertNull(row.getWmMoveGoodsId());
    }

    @Test
    @DisplayName("下发：旧版本号 409，下发后再下发是非法跃迁；成功后版本 +1 且写入 wm_move_goods_id")
    void markDispatchedGuardsVersionAndStatus() {
        inTx(() -> repository.prepare(command("d-3", "corr-3").build()));

        S2RelocException stale = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.markDispatched("d-3", 99, "mv-1")));
        assertEquals("VERSION_CONFLICT", stale.errorCode());

        assertEquals(2, (int) inTx(() -> repository.markDispatched("d-3", 1, "mv-1")));
        RelocationDraftRow dispatched = inTx(() -> repository.load("d-3"));
        assertEquals(RelocationStatus.DISPATCHED.name(), dispatched.getStatus());
        assertEquals("mv-1", dispatched.getWmMoveGoodsId());

        S2RelocException again = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.markDispatched("d-3", 2, "mv-2")));
        assertEquals("INVALID_TRANSITION", again.errorCode());
    }

    @Test
    @DisplayName("结案：未下发不能结案；下发后 DONE → PARTIAL_FAILED 是倒边，被拒")
    void finishRequiresDispatchAndRejectsBackEdge() {
        inTx(() -> repository.prepare(command("d-4", "corr-4").build()));

        S2RelocException early = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.finish("d-4", 1, RelocationStatus.DONE)));
        assertEquals("INVALID_TRANSITION", early.errorCode());

        inTx(() -> repository.markDispatched("d-4", 1, "mv-4"));
        assertEquals(3, (int) inTx(() -> repository.finish("d-4", 2, RelocationStatus.DONE)));

        S2RelocException back = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.finish("d-4", 3, RelocationStatus.PARTIAL_FAILED)));
        assertEquals("INVALID_TRANSITION", back.errorCode());
    }

    @Test
    @DisplayName("部分失败可再收敛到 DONE；人工裁定 FAILED_FINAL 后到终态")
    void partialFailurePaths() {
        inTx(() -> repository.prepare(command("d-5", "corr-5").build()));
        inTx(() -> repository.markDispatched("d-5", 1, "mv-5"));
        assertEquals(3, (int) inTx(() -> repository.finish("d-5", 2, RelocationStatus.PARTIAL_FAILED)));
        assertEquals(4, (int) inTx(() -> repository.finish("d-5", 3, RelocationStatus.FAILED_FINAL)));

        S2RelocException closed = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.finish("d-5", 4, RelocationStatus.DONE)));
        assertEquals("INVALID_TRANSITION", closed.errorCode());
    }

    @Test
    @DisplayName("取消只对 PREPARED 生效")
    void cancelOnlyFromPrepared() {
        inTx(() -> repository.prepare(command("d-6", "corr-6").build()));
        assertEquals(2, (int) inTx(() -> repository.cancel("d-6", 1)));

        inTx(() -> repository.prepare(command("d-7", "corr-7").build()));
        inTx(() -> repository.markDispatched("d-7", 1, "mv-7"));
        S2RelocException late = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.cancel("d-7", 2)));
        assertEquals("INVALID_TRANSITION", late.errorCode());
    }

    @Test
    @DisplayName("对账：PENDING → MANUAL_VERIFIED → OK；OK 之后再到 DRIFT_FROZEN 被拒")
    void reconcileTransitionsInDb() {
        inTx(() -> repository.prepare(command("d-8", "corr-8").build()));
        assertEquals(2, (int) inTx(() -> repository.markReconcile("d-8", 1, ReconcileStatus.MANUAL_VERIFIED)));
        assertEquals(3, (int) inTx(() -> repository.markReconcile("d-8", 2, ReconcileStatus.OK)));

        S2RelocException frozen = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.markReconcile("d-8", 3, ReconcileStatus.DRIFT_FROZEN)));
        assertEquals("INVALID_RECONCILE_TRANSITION", frozen.errorCode());
    }

    @Test
    @DisplayName("入参非法在建单前被拒，库里不留行")
    void invalidCommandLeavesNoRow() throws SQLException {
        S2RelocException zero = assertThrows(S2RelocException.class,
                () -> inTx(() -> repository.prepare(command("d-9", "corr-9")
                        .moveQty(new BigDecimal("0.000")).build())));
        assertEquals("RELOCATION_QTY_INVALID", zero.errorCode());
        assertEquals(0L, scalar("SELECT COUNT(*) FROM wm_s2_relocation_draft"));
    }

    @Test
    @DisplayName("事务外读写直接拒绝；表缺失时建单返 503")
    void transactionAndMissingTableGuards() throws SQLException {
        assertThrows(IllegalStateException.class,
                () -> repository.load("d-1"));

        execute("DROP TABLE wm_s2_relocation_draft");
        try {
            S2RelocException unavailable = assertThrows(S2RelocException.class,
                    () -> inTx(() -> repository.prepare(command("d-10", "corr-10").build())));
            assertEquals(503, unavailable.httpStatus());
        } finally {
            runMigration();
        }
        assertNull(inTx(() -> repository.load("d-1")));
    }

    // ---------- 夹具与工具 ----------

    private RelocationDraftCommand.Builder command(String draftId, String correlationId) {
        return RelocationDraftCommand.builder()
                .draftId(draftId)
                .correlationId(correlationId)
                .proposalId("p-" + draftId)
                .putawayTaskId("t-" + draftId)
                .srcLocationCode("A-01-01")
                .srcPalletId("PLT-" + draftId)
                .dstLocationCode("B-01-01")
                .cusCode("C01")
                .goodsId("G01")
                .moveQty(new BigDecimal("12.000"))
                .dstReservationId("r-dst-" + draftId)
                .waitReservationId("r-wait-" + draftId);
    }

    private <T> T inTx(ThrowingSupplier<T> work) {
        return transactionTemplate.execute(status -> {
            try {
                return work.get();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private interface ThrowingSupplier<T> {
        T get() throws Exception;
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
        runMigration();
    }

    private void runMigration() {
        for (String statement : splitStatements(readMigration())) {
            executeOn(schemaUrl(), statement);
        }
    }

    private static String readMigration() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("documents/02、项目需求/数据库/" + MIGRATION);
            if (Files.isRegularFile(candidate)) {
                try {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    throw new IllegalStateException("读迁移件失败: " + candidate, e);
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到迁移件 " + MIGRATION);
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

    private void execute(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private int countColumns(String table) throws SQLException {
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
        }
    }

    private long scalar(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
