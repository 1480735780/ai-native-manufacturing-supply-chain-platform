package com.zeroone.star.outgoodsmanage.s1.exec;

import com.zeroone.star.project.s1.idempotency.S1IdempotencyContext;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyCoordinator;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyDecision;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyGate;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：协议测试 1（幂等并发撞键、锁等待超时）真库集成验证。
 * </p>
 *
 * <p>
 * 设计文档 §4.4 里的 7 项协议测试，第 1 项要求「双线程同 key 打 Java 写端点 → 仅 1 次业务写、
 * 败者返缓存 200；锁等待超时返 409」。本类不做 HTTP，而是直接压真正承担这条语义的三件东西：
 * {@link S1IdempotencyGate}（先插门闩 + 回放判定）、{@link S1IdempotencyCoordinator}（键与响应缓存）、
 * 以及真实 MySQL 的 {@code s1_idempotency_record} 唯一键与行锁。
 * </p>
 *
 * <p>
 * <b>为什么不是 Mock：</b>这条协议的全部难点都在数据库里——唯一键冲突在什么时刻发生、
 * 败者被挡在业务写之前还是之后、{@code SELECT ... FOR UPDATE} 在 REPEATABLE READ 下能否读到
 * 别人已提交的行、锁等待超时是 1205 还是死锁 1213。Mock 一个都测不出来。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1IdempotencyConcurrencyMySqlIT {

    /** 临时 schema：绝不写 zo_wms。 */
    private static final String IT_SCHEMA = "s1_idem_conc_it";

    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s1.it.port", "3306");
    private static final String USER = System.getProperty("s1.it.user", "root");
    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");

    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    /** 锁等待只给 1 秒：否则「超时返 409」的用例要跑默认的 50 秒。 */
    private static final String SHORT_TIMEOUT_PARAMS = PARAMS + "&sessionVariables=innodb_lock_wait_timeout=1";

    private static final String RECORD = "s1_idempotency_record";
    private static final String FAILURE = "s1_idempotency_failure_log";
    private static final String DISPATCH = "s1_outsource_dispatch";

    private static final String SERVICE = "j7";
    private static final String ENDPOINT = "/outbound/s1/outsource-dispatch";

    private static DataSource dataSource;
    private static JdbcTemplate jdbc;
    private static S1IdempotencyGate gate;
    private static TransactionTemplate tx;

    private static DataSource shortTimeoutDataSource;
    private static S1IdempotencyGate shortTimeoutGate;
    private static TransactionTemplate shortTimeoutTx;

    private static boolean zoWmsHadRecordTableBefore;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsHadRecordTableBefore = zoWmsHasTable();
        rebuildSchema();

        dataSource = newDataSource(PARAMS);
        jdbc = new JdbcTemplate(dataSource);
        gate = new S1IdempotencyGate(dataSource);
        tx = newTransactionTemplate(dataSource);

        shortTimeoutDataSource = newDataSource(SHORT_TIMEOUT_PARAMS);
        shortTimeoutGate = new S1IdempotencyGate(shortTimeoutDataSource);
        shortTimeoutTx = newTransactionTemplate(shortTimeoutDataSource);

        System.out.println("[IT] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，迁移语句数=" + migrationStatements().size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        System.out.println("[IT] 幂等账本行数=" + count(RECORD) + "，业务行数=" + count(DISPATCH));
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
        } else {
            dropSchema();
        }
        assertEquals(zoWmsHadRecordTableBefore, zoWmsHasTable(),
                "集成测试不应在 zo_wms 里创建 " + RECORD);
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE TABLE " + RECORD);
        jdbc.execute("TRUNCATE TABLE " + FAILURE);
        jdbc.execute("TRUNCATE TABLE " + DISPATCH);
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("迁移文件在真库建出幂等表与失败账本，列与状态口径齐全")
    void migrationCreatesLedgerTables() {
        List<String> recordColumns = jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?", String.class, IT_SCHEMA, RECORD);
        assertEquals(9, recordColumns.size(), "s1_idempotency_record 应有 9 列：" + recordColumns);
        assertTrue(recordColumns.containsAll(Arrays.asList("idempotency_key", "service_name", "endpoint",
                "actor_id", "request_hash", "status", "response_json", "created_at", "updated_at")),
                "列清单不符：" + recordColumns);

        List<String> failureColumns = jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?", String.class, IT_SCHEMA, FAILURE);
        assertEquals(6, failureColumns.size(), "s1_idempotency_failure_log 应有 6 列：" + failureColumns);

        Integer statusWidth = jdbc.queryForObject(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = 'status'",
                Integer.class, IT_SCHEMA, RECORD);
        assertEquals(24, statusWidth, "status 要能装下 COMMITTED_PENDING_RESP(21)");
    }

    @Test
    @DisplayName("同一 key 同一请求体：写一次业务，第二次原样回放缓存响应")
    void successPathWritesOnceThenReplays() {
        String key = S1IdempotencyKeys.forwardKey("EXE-REPLAY", 1);
        S1IdempotencyContext context = context(key, hashOf("A-1"));

        String cached = tx.execute(status -> {
            S1IdempotencyDecision decision = gate.acquire(context);
            assertTrue(decision.isProceed(), "首次调用应抢到门闩");
            insertDispatch("OSD-REPLAY", "EXE-REPLAY");
            String json = "{\"dispatchId\":\"OSD-REPLAY\",\"executed\":true}";
            gate.complete(context, json);
            return json;
        });

        S1IdempotencyDecision replay = tx.execute(status -> gate.acquire(context));
        assertNotNull(replay);
        assertTrue(replay.isReplay(), "第二次同 key 同哈希必须是回放，不能重新执行业务");
        assertEquals(cached, replay.getCachedResponseJson());
        assertEquals(1, count(DISPATCH), "业务表只能有一行");
        assertEquals("SUCCEEDED", statusOf(key));
    }

    @Test
    @DisplayName("同一 key 不同请求体：422 拒绝，业务不重复")
    void sameKeyDifferentHashIsUnprocessable() {
        String key = S1IdempotencyKeys.forwardKey("EXE-HASH", 1);
        tx.execute(status -> {
            gate.acquire(context(key, hashOf("A-1")));
            insertDispatch("OSD-HASH", "EXE-HASH");
            gate.complete(context(key, hashOf("A-1")), "{\"ok\":true}");
            return null;
        });

        S1IdempotencyException ex = assertThrows(S1IdempotencyException.class,
                () -> tx.execute(status -> gate.acquire(context(key, hashOf("A-2")))));
        assertEquals(422, ex.getStatus());
        assertEquals("IDEMPOTENCY_HASH_MISMATCH", ex.getCode());
        assertEquals(1, count(DISPATCH));
    }

    @Test
    @DisplayName("两线程同 key 并发：只有一次业务写，败者回放缓存响应")
    void concurrentSameKeyWritesBusinessOnce() throws Exception {
        String key = S1IdempotencyKeys.forwardKey("EXE-CONC", 1);
        String requestHash = hashOf("A-1");
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger proceed = new AtomicInteger();
        AtomicInteger replay = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> task = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                tx.execute(status -> {
                    S1IdempotencyDecision decision = gate.acquire(context(key, requestHash));
                    if (decision.isProceed()) {
                        proceed.incrementAndGet();
                        insertDispatch("OSD-CONC", "EXE-CONC");
                        gate.complete(context(key, requestHash), "{\"dispatchId\":\"OSD-CONC\"}");
                    } else {
                        replay.incrementAndGet();
                        assertEquals("{\"dispatchId\":\"OSD-CONC\"}", decision.getCachedResponseJson());
                    }
                    return null;
                });
                return null;
            };
            Future<Void> first = pool.submit(task);
            Future<Void> second = pool.submit(task);
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, proceed.get(), "抢到门闩的必须只有一个线程");
        assertEquals(1, replay.get(), "败者必须走回放，而不是再写一次业务");
        assertEquals(1, count(DISPATCH), "并发下业务表只能有一行");
        assertEquals("SUCCEEDED", statusOf(key));
    }

    @Test
    @DisplayName("账本停在 COMMITTED_PENDING_RESP（崩溃遗留）：409 在途，不许当没做过")
    void pendingRecordBlocksRetry() {
        String key = S1IdempotencyKeys.forwardKey("EXE-PENDING", 1);
        jdbc.update("INSERT INTO " + RECORD
                        + " (idempotency_key, service_name, endpoint, actor_id, request_hash, status)"
                        + " VALUES (?, ?, ?, ?, ?, 'COMMITTED_PENDING_RESP')",
                key, SERVICE, ENDPOINT, "ckjl01", hashOf("A-1"));

        S1IdempotencyException ex = assertThrows(S1IdempotencyException.class,
                () -> tx.execute(status -> gate.acquire(context(key, hashOf("A-1")))));
        assertEquals(409, ex.getStatus());
        assertEquals("IDEMPOTENCY_IN_FLIGHT", ex.getCode());
        assertEquals(0, count(DISPATCH), "在途时不能放任何业务写进去");
    }

    @Test
    @DisplayName("门闩行被别的事务长时间占着：锁等待超时返 409，不是 500")
    void lockWaitTimeoutIsConflict() throws Exception {
        String key = S1IdempotencyKeys.forwardKey("EXE-LOCK", 1);
        String requestHash = hashOf("A-1");

        try (Connection holder = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD)) {
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement("INSERT INTO " + RECORD
                    + " (idempotency_key, service_name, endpoint, actor_id, request_hash, status)"
                    + " VALUES (?, ?, ?, ?, ?, 'COMMITTED_PENDING_RESP')")) {
                ps.setString(1, key);
                ps.setString(2, SERVICE);
                ps.setString(3, ENDPOINT);
                ps.setString(4, "ckjl01");
                ps.setString(5, requestHash);
                ps.executeUpdate();
            }

            S1IdempotencyException ex = assertThrows(S1IdempotencyException.class,
                    () -> shortTimeoutTx.execute(status -> shortTimeoutGate.acquire(context(key, requestHash))));
            assertEquals(409, ex.getStatus());
            assertEquals("IDEMPOTENCY_LOCK_TIMEOUT", ex.getCode());

            holder.rollback();
        }
    }

    @Test
    @DisplayName("正向已补偿：同 key 再来一次是 409，不是回放也不是重执行")
    void compensatedRecordRejectsReplay() {
        String key = S1IdempotencyKeys.forwardKey("EXE-COMP", 1);
        tx.execute(status -> {
            gate.acquire(context(key, hashOf("A-1")));
            insertDispatch("OSD-COMP", "EXE-COMP");
            gate.complete(context(key, hashOf("A-1")), "{\"ok\":true}");
            return null;
        });

        assertTrue(gate.markCompensated(key), "已成功的正向记录应能被置为 COMPENSATED");

        S1IdempotencyException ex = assertThrows(S1IdempotencyException.class,
                () -> tx.execute(status -> gate.acquire(context(key, hashOf("A-1")))));
        assertEquals(409, ex.getStatus());
        assertEquals("IDEMPOTENCY_ALREADY_COMPENSATED", ex.getCode());
    }

    @Test
    @DisplayName("终态失败账本有行：重试直接 409，不再把业务做一遍")
    void terminalFailureBlocksRetry() {
        String key = S1IdempotencyKeys.forwardKey("EXE-FAIL", 1);
        S1IdempotencyContext context = context(key, hashOf("A-1"));

        gate.logFailure(context, "OUTSOURCE_DISPATCH_NOT_FOUND", "派工单不存在");
        assertEquals("OUTSOURCE_DISPATCH_NOT_FOUND", jdbc.queryForObject(
                "SELECT error_code FROM " + FAILURE + " WHERE idempotency_key = ?", String.class, key));

        S1IdempotencyException ex = assertThrows(S1IdempotencyException.class,
                () -> tx.execute(status -> gate.acquire(context)));
        assertEquals(409, ex.getStatus());
        assertEquals("IDEMPOTENCY_TERMINAL_FAILURE", ex.getCode());
        assertEquals(0, count(DISPATCH));
    }

    @Test
    @DisplayName("首事务未提交时对账读不到行（NOT_FOUND）：按原键 + 同哈希重试只有一次业务写")
    void notFoundOnUncommittedLatchThenRetryReplays() throws Exception {
        String key = S1IdempotencyKeys.forwardKey("EXE-INTX", 1);
        String requestHash = hashOf("A-1");

        try (Connection holder = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD)) {
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement("INSERT INTO " + RECORD
                    + " (idempotency_key, service_name, endpoint, actor_id, request_hash, status)"
                    + " VALUES (?, ?, ?, ?, ?, 'COMMITTED_PENDING_RESP')")) {
                ps.setString(1, key);
                ps.setString(2, SERVICE);
                ps.setString(3, ENDPOINT);
                ps.setString(4, "ckjl01");
                ps.setString(5, requestHash);
                ps.executeUpdate();
            }

            // 另一条连接（只读对账端点用的就是这种连接）：看不见未提交的门闩行。
            Integer visible = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM " + RECORD + " WHERE idempotency_key = ?", Integer.class, key);
            assertEquals(0, visible, "未提交事务里的门闩行对别的事务不可见，这正是 NOT_FOUND 的含义");

            // 首事务继续把业务写完并提交。
            try (PreparedStatement ps = holder.prepareStatement("INSERT INTO " + DISPATCH
                    + " (dispatch_id, execution_id, warehouse_code, wave_id, headcount, duration_hours,"
                    + " unit_price, estimated_cost, status, created_by)"
                    + " VALUES ('OSD-INTX', 'EXE-INTX', 'WH-01', 'WAVE-1', 2, 1.50, 10.00, 30.00,"
                    + " 'DISPATCHED', 'ckjl01')")) {
                ps.executeUpdate();
            }
            try (PreparedStatement ps = holder.prepareStatement("UPDATE " + RECORD
                    + " SET status = 'SUCCEEDED', response_json = ? WHERE idempotency_key = ?")) {
                ps.setString(1, "{\"dispatchId\":\"OSD-INTX\"}");
                ps.setString(2, key);
                ps.executeUpdate();
            }
            holder.commit();
        }

        S1IdempotencyDecision decision = tx.execute(status -> gate.acquire(context(key, requestHash)));
        assertNotNull(decision);
        assertTrue(decision.isReplay(), "重试必须命中回放：NOT_FOUND 不等于失败");
        assertEquals("{\"dispatchId\":\"OSD-INTX\"}", decision.getCachedResponseJson());
        assertEquals(1, count(DISPATCH), "重试不得产生第二次业务写");
    }
    // ---------------------------------------------------------------- 断言辅助

    private static S1IdempotencyContext context(String key, String requestHash) {
        return new S1IdempotencyContext(key, SERVICE, ENDPOINT, "ckjl01", requestHash);
    }

    private static String hashOf(String scopeValue) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("warehouse", "WH-01");
        scope.put("waveId", "WAVE-1");
        scope.put("entityIds", java.util.Collections.singletonList(scopeValue));
        return S1IdempotencyKeys.requestHash(scope);
    }

    /** 事务内写业务表：用 DataSourceUtils 拿当前事务连接，绝不另开连接。 */
    private static void insertDispatch(String dispatchId, String executionId) {
        try {
            Connection connection = DataSourceUtils.getConnection(dataSource);
            try (PreparedStatement ps = connection.prepareStatement("INSERT INTO " + DISPATCH
                    + " (dispatch_id, execution_id, warehouse_code, wave_id, headcount, duration_hours,"
                    + " unit_price, estimated_cost, status, created_by)"
                    + " VALUES (?, ?, 'WH-01', 'WAVE-1', 2, 1.50, 10.00, 30.00, 'DISPATCHED', 'ckjl01')")) {
                ps.setString(1, dispatchId);
                ps.setString(2, executionId);
                ps.executeUpdate();
            }
        } catch (Exception ex) {
            throw new IllegalStateException("业务写失败：" + ex.getMessage(), ex);
        }
    }

    private static int count(String table) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private static String statusOf(String key) {
        return jdbc.queryForObject("SELECT status FROM " + RECORD + " WHERE idempotency_key = ?",
                String.class, key);
    }

    // ---------------------------------------------------------------- 基础设施

    private static DataSource newDataSource(String params) {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + params, USER, PASSWORD);
        ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return ds;
    }

    private static TransactionTemplate newTransactionTemplate(DataSource ds) {
        PlatformTransactionManager manager = new DataSourceTransactionManager(ds);
        return new TransactionTemplate(manager);
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (Exception ex) {
            System.out.println("[IT] 连不上 " + HOST + ":" + PORT + "：" + ex.getMessage());
            return false;
        }
    }

    private static String serverVersion() {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT VERSION()")) {
            return rs.next() ? rs.getString(1) : "unknown";
        } catch (Exception ex) {
            return "unknown";
        }
    }

    private static void rebuildSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            st.execute("CREATE DATABASE " + IT_SCHEMA
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        }
        List<String> statements = migrationStatements();
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            for (String ddl : statements) {
                st.execute(ddl);
            }
        }
    }

    private static void dropSchema() {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            System.out.println("[IT] 已销毁临时 schema " + IT_SCHEMA);
        } catch (Exception ex) {
            System.out.println("[IT] 销毁 schema 失败（请手工清理 " + IT_SCHEMA + "）：" + ex.getMessage());
        }
    }

    private static boolean zoWmsHasTable() {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.TABLES"
                     + " WHERE TABLE_SCHEMA = 'zo_wms' AND TABLE_NAME = '" + RECORD + "'")) {
            return rs.next() && rs.getInt(1) > 0;
        } catch (Exception ex) {
            System.out.println("[IT] 读取 zo_wms 表清单失败：" + ex.getMessage());
            return false;
        }
    }

    /**
     * 读仓库里的真实迁移文件并按 {@code ;} 切句。
     * <p>{@code USE zo_wms} 被剔除：集成测试要落在临时 schema 上，不能碰开发库。</p>
     */
    private static List<String> migrationStatements() {
        Path file = ddlDirectory().resolve("migrate_s1_m3_exec_safety.sql");
        List<String> statements = new ArrayList<>();
        try {
            String raw = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            StringBuilder current = new StringBuilder();
            for (String line : raw.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                    continue;
                }
                current.append(line).append('\n');
                if (trimmed.endsWith(";")) {
                    String statement = current.toString().trim();
                    statement = statement.substring(0, statement.length() - 1).trim();
                    if (!statement.toUpperCase().startsWith("USE ")) {
                        statements.add(statement);
                    }
                    current.setLength(0);
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("读取迁移文件失败：" + file + "，" + ex.getMessage(), ex);
        }
        if (statements.isEmpty()) {
            throw new IllegalStateException("迁移文件里没切出任何语句：" + file);
        }
        return statements;
    }

    private static Path ddlDirectory() {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6 && current != null; i++) {
            Path candidate = current.resolve("documents").resolve("02、项目需求").resolve("数据库");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到 DDL 目录（documents/02、项目需求/数据库），user.dir="
                + System.getProperty("user.dir"));
    }
}
