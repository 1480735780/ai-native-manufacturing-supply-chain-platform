package com.zeroone.star.stockln.s2.idempotency;

import com.zeroone.star.project.s2.idempotency.AgentExecGrantLedger;
import com.zeroone.star.project.s2.idempotency.AgentIdempotencyCommand;
import com.zeroone.star.project.s2.idempotency.AgentIdempotencyDecision;
import com.zeroone.star.project.s2.idempotency.AgentIdempotencyException;
import com.zeroone.star.project.s2.idempotency.AgentIdempotencyGate;
import com.zeroone.star.project.s2.idempotency.AgentIdempotencyStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>S2 S0 写安全底座 · 真实 MySQL 集成验证。</p>
 *
 * <p>单测能证明判定分支，证明不了「这套协议跑在真表上还成立」。本类证三件事：</p>
 * <ul>
 *     <li>仓库里的 DDL 真的能被 MySQL 执行，且重复执行不炸（迁移件不是「看起来对」）；</li>
 *     <li>Phase 1 的占位行在**没有外层事务**时也能被别的连接看见 —— 这是三阶段设计的地基，
 *         如果占位行跟着业务事务走，整套设计就退化成 S1 的同事务模型；</li>
 *     <li>主键真的能挡住同键第二次占位，并把重放/冲突/终态三条分支走通。</li>
 * </ul>
 *
 * @author S2
 * @version 1.0.0
 */
@DisplayName("S2 S0 写安全底座 · 真实 MySQL 集成验证")
class AgentIdempotencyMySqlIT {

    private static final String IT_SCHEMA = "s2_s0_it";
    private static final String MIGRATION = "migrate_s2_s0_write_safety.sql";
    private static final String HOST = System.getProperty("s2.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.it.port", "3306");
    private static final String USER = System.getProperty("s2.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private static AnnotationConfigApplicationContext context;
    private static AgentIdempotencyGate gate;
    private static AgentExecGrantLedger ledger;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static List<String> zoWmsTablesBefore;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsTablesBefore = snapshotZoWmsAgentTables();
        rebuildSchema();

        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");

        context = new AnnotationConfigApplicationContext();
        context.registerBean("itDataSource", DataSource.class, () -> dataSource);
        context.refresh();

        DataSource bean = context.getBean(DataSource.class);
        gate = new AgentIdempotencyGate(bean);
        ledger = new AgentExecGrantLedger(bean);
        jdbc = new JdbcTemplate(bean);
        tx = new TransactionTemplate(new DataSourceTransactionManager(bean));

        System.out.println("[IT] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，开发库 zo_wms 中 agent_* 表数=" + zoWmsTablesBefore.size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (Boolean.getBoolean("s2.it.keepSchema")) {
            System.out.println("[IT] -Ds2.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看");
        } else {
            dropSchema();
        }
        assertEquals(zoWmsTablesBefore, snapshotZoWmsAgentTables(),
                "集成测试不应在 zo_wms 里创建任何 agent_* 表");
    }

    @BeforeEach
    void cleanTables() {
        jdbc.execute("TRUNCATE TABLE agent_idempotency_record");
        jdbc.execute("TRUNCATE TABLE agent_idempotency_failure_log");
        jdbc.execute("TRUNCATE TABLE agent_exec_grant_used");
    }

    // ---------------------------------------------------------------- 迁移件

    @Test
    @DisplayName("迁移脚本可重复执行，且四张表与两张归档表都在")
    void migrationIsRerunnable() throws Exception {
        executeMigration();
        executeMigration();
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables"
                        + " WHERE table_schema = ? AND table_name LIKE 'agent\\_%'",
                String.class, IT_SCHEMA);
        assertTrue(tables.contains("agent_idempotency_record"), "缺幂等主表");
        assertTrue(tables.contains("agent_idempotency_record_archive"), "缺幂等归档表");
        assertTrue(tables.contains("agent_idempotency_failure_log"), "缺失败明细表");
        assertTrue(tables.contains("agent_exec_grant_used"), "缺授权消费表");
        assertTrue(tables.contains("agent_exec_grant_used_archive"), "缺授权归档表");
    }

    // ---------------------------------------------------------------- 三阶段

    @Test
    @DisplayName("Phase 1 占位行独立提交：没有外层事务时别的连接也能看见")
    void placeholderSurvivesWithoutOuterTransaction() throws Exception {
        AgentIdempotencyCommand command = cmd("bag-1", "hash-a");
        assertTrue(gate.begin(command).isProceed(), "首次请求应拿到执行权");

        try (Connection other = openItSchema(); Statement statement = other.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT status FROM agent_idempotency_record WHERE idempotency_key = 'bag-1'")) {
            assertTrue(rs.next(), "占位行必须在门闩返回前就提交，否则复算不出「做过」");
            assertEquals(AgentIdempotencyStatus.IN_PROGRESS, rs.getString(1));
        }
    }

    @Test
    @DisplayName("完成后再来同键同体：重放响应，不再执行业务")
    void completedRequestReplays() {
        AgentIdempotencyCommand command = cmd("bag-2", "hash-a");
        assertTrue(gate.begin(command).isProceed());
        tx.executeWithoutResult(status -> gate.complete(command, 200, "{\"ok\":true}"));

        AgentIdempotencyDecision replay = gate.begin(command);
        assertTrue(replay.isReplay(), "已完成应重放，实际 " + replay);
        assertEquals(200, replay.getHttpStatus());
        assertEquals("{\"ok\":true}", replay.getResponseJson());
        assertEquals(1, countRecords(), "重放不应新增台账行");
    }

    @Test
    @DisplayName("同键在途：409 IDEMPOTENCY_IN_PROGRESS")
    void inProgressConflicts() {
        AgentIdempotencyCommand command = cmd("bag-3", "hash-a");
        assertTrue(gate.begin(command).isProceed());

        AgentIdempotencyDecision second = gate.begin(command);
        assertTrue(second.isConflict(), "在途应冲突，实际 " + second);
        assertEquals(409, second.getHttpStatus());
        assertEquals(AgentIdempotencyStatus.ERR_IN_PROGRESS, second.getErrorCode());
    }

    @Test
    @DisplayName("同键异体：422 IDEMPOTENCY_KEY_REUSED（客户端 bug，绝不当重放放行）")
    void differentPayloadRejected() {
        assertTrue(gate.begin(cmd("bag-4", "hash-a")).isProceed());

        AgentIdempotencyDecision other = gate.begin(cmd("bag-4", "hash-b"));
        assertTrue(other.isConflict(), "同键异体应冲突，实际 " + other);
        assertEquals(422, other.getHttpStatus());
        assertEquals(AgentIdempotencyStatus.ERR_KEY_REUSED, other.getErrorCode());
    }

    @Test
    @DisplayName("业务回滚后 Phase 3 置 FAILED 并留失败明细，第三次请求得到终态冲突")
    void businessRollbackMarksFailed() {
        AgentIdempotencyCommand command = cmd("bag-5", "hash-a");
        assertTrue(gate.begin(command).isProceed());
        try {
            tx.executeWithoutResult(status -> {
                throw new IllegalStateException("模拟业务写失败");
            });
        } catch (IllegalStateException expected) {
            // 预期内：业务事务回滚
        }
        gate.markFailed(command, "PUTAWAY_CONFLICT", "库位被占用");

        assertEquals(AgentIdempotencyStatus.FAILED, statusOf("bag-5"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_idempotency_failure_log WHERE idempotency_key = 'bag-5'",
                Integer.class), "失败明细必须留证");

        AgentIdempotencyDecision third = gate.begin(command);
        assertTrue(third.isConflict(), "终态应冲突，实际 " + third);
        assertEquals(AgentIdempotencyStatus.ERR_TERMINAL_FAILURE, third.getErrorCode());
    }

    @Test
    @DisplayName("Stale 回收：超时占位置 FAILED_TIMEOUT，并写明细")
    void stalePlaceholderReaped() {
        AgentIdempotencyCommand command = cmd("bag-6", "hash-a");
        assertTrue(gate.begin(command).isProceed());
        // 手工把 updated_at 拨回 2 小时前，模拟进程崩在中间
        jdbc.update("UPDATE agent_idempotency_record"
                        + " SET updated_at = DATE_SUB(NOW(3), INTERVAL 7200 SECOND)"
                        + " WHERE idempotency_key = 'bag-6'");

        assertEquals(1, gate.reapStale(Duration.ofMinutes(30), 10), "应回收一行");
        assertEquals(AgentIdempotencyStatus.FAILED_TIMEOUT, statusOf("bag-6"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_idempotency_failure_log"
                        + " WHERE idempotency_key = 'bag-6' AND error_code = ?",
                Integer.class, AgentIdempotencyStatus.ERR_STALE_TIMEOUT));

        AgentIdempotencyDecision retry = gate.begin(command);
        assertTrue(retry.isConflict(), "被回收后应冲突，实际 " + retry);
        assertEquals(AgentIdempotencyStatus.ERR_FAILED_TIMEOUT, retry.getErrorCode());
    }

    @Test
    @DisplayName("complete 在事务外调用必须硬失败，而不是悄悄写成独立事务")
    void completeRequiresTransaction() {
        AgentIdempotencyCommand command = cmd("bag-7", "hash-a");
        assertTrue(gate.begin(command).isProceed());
        AgentIdempotencyException error = assertThrows(AgentIdempotencyException.class,
                () -> gate.complete(command, 200, "{}"));
        assertEquals("IDEMPOTENCY_TX_REQUIRED", error.getErrorCode());
    }

    // ---------------------------------------------------------------- ExecGrant

    @Test
    @DisplayName("ExecGrant 只能消费一次：第二次撞主键返回 false")
    void grantConsumedOnlyOnce() {
        Timestamp expiresAt = Timestamp.valueOf(LocalDateTime.now().plusMinutes(10));
        boolean[] results = new boolean[2];
        tx.executeWithoutResult(status -> {
            results[0] = ledger.consume("jti-1", "v2", "S2", "exec-1", "PUTAWAY_APPLY", expiresAt);
            results[1] = ledger.consume("jti-1", "v2", "S2", "exec-1", "PUTAWAY_APPLY", expiresAt);
        });
        assertTrue(results[0], "首次消费应成功");
        assertFalse(results[1], "同 jti 第二次必须被主键挡下");
        assertTrue(ledger.isConsumed("jti-1"));
        assertFalse(ledger.isConsumed("jti-unknown"));
    }

    // ---------------------------------------------------------------- 工具

    private static AgentIdempotencyCommand cmd(String key, String hash) {
        return AgentIdempotencyCommand.of("S2", key, "putaway.apply", hash);
    }

    private static int countRecords() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_idempotency_record", Integer.class);
        return count == null ? 0 : count;
    }

    private static String statusOf(String key) {
        return jdbc.queryForObject(
                "SELECT status FROM agent_idempotency_record WHERE idempotency_key = ?",
                String.class, key);
    }

    private static Connection openItSchema() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
    }

    private static void executeMigration() throws Exception {
        List<String> statements = splitStatements(readMigration());
        try (Connection connection = openItSchema(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String readMigration() throws Exception {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (Path cursor = dir; cursor != null; cursor = cursor.getParent()) {
            Path candidate = cursor.resolve("documents/02、项目需求/数据库/" + MIGRATION);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalStateException("找不到迁移件 " + MIGRATION + "（从 " + dir + " 向上没找到 documents/）");
    }

    static List<String> splitStatements(String sql) {
        StringBuilder body = new StringBuilder();
        for (String line : sql.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            body.append(line).append('\n');
        }
        List<String> statements = new ArrayList<>();
        for (String chunk : body.toString().split(";")) {
            String statement = chunk.trim();
            if (!statement.isEmpty()) {
                statements.add(statement);
            }
        }
        return statements;
    }

    private static void rebuildSchema() throws Exception {
        dropSchema();
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + IT_SCHEMA
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        }
        executeMigration();
    }

    private static void dropSchema() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        }
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private static String serverVersion() {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return connection.getMetaData().getDatabaseProductVersion();
        } catch (SQLException e) {
            return "unknown";
        }
    }

    private static List<String> snapshotZoWmsAgentTables() {
        List<String> tables = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/zo_wms" + PARAMS, USER, PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT table_name FROM information_schema.tables"
                             + " WHERE table_schema = 'zo_wms' AND table_name LIKE 'agent\\_%'"
                             + " ORDER BY table_name")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("快照 zo_wms 的 agent_* 表失败", e);
        }
        return tables;
    }
}
