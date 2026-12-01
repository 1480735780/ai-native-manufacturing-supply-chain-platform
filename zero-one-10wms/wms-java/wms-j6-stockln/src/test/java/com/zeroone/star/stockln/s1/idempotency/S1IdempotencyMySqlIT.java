package com.zeroone.star.stockln.s1.idempotency;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：S1 幂等对账端点 · 真实 MySQL 集成验证
 * </p>
 *
 * <p>
 * 单测证明的是判定逻辑，这里证明的是**判定跑在真表上仍然成立**，具体三件事：
 * </p>
 * <ul>
 *     <li>仓库里的 DDL 能被真 MySQL 执行（迁移脚本不是"看起来对"）；</li>
 *     <li>主键唯一约束真的能挡住同键第二行——整个"先插后写"协议就靠它；</li>
 *     <li>表被 DROP 之后，端点报的是 503 能力不可用（Spring 的异常翻译带着 1146 上来），
 *         而不是 {@code NOT_FOUND}；否则调用方会无限重试一个永远查不到的键。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("M3 幂等对账端点 · 真实 MySQL 集成验证")
class S1IdempotencyMySqlIT {

    private static final String IT_SCHEMA = "s1_idem_it";
    private static final String MIGRATION = "migrate_s1_m3_exec_safety.sql";
    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s1.it.port", "3306");
    private static final String USER = System.getProperty("s1.it.user", "root");
    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private static AnnotationConfigApplicationContext context;
    private static S1IdempotencyLookupService lookupService;
    private static JdbcTemplate jdbc;
    private static List<String> zoWmsTablesBefore;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsTablesBefore = snapshotZoWmsIdemTables();
        rebuildSchema();

        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");

        context = new AnnotationConfigApplicationContext();
        context.registerBean("itDataSource", DataSource.class, () -> dataSource);
        context.register(ItConfig.class);
        context.refresh();

        lookupService = new S1IdempotencyLookupService();
        ReflectionTestUtils.setField(lookupService, "idempotencyMapper",
                context.getBean(S1IdempotencyMapper.class));
        jdbc = new JdbcTemplate(dataSource);

        System.out.println("[IT] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，开发库 zo_wms 中 s1_idempotency* 表数=" + zoWmsTablesBefore.size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
        } else {
            dropSchema();
        }
        assertEquals(zoWmsTablesBefore, snapshotZoWmsIdemTables(),
                "集成测试不应在 zo_wms 里创建任何 s1_idempotency* 表");
    }

    @BeforeEach
    void cleanTables() {
        jdbc.execute("TRUNCATE TABLE s1_idempotency_record");
        jdbc.execute("TRUNCATE TABLE s1_idempotency_failure_log");
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("迁移脚本可重复执行：IF NOT EXISTS 保证第二次也不炸，且两张表都在")
    void migrationIsRerunnable() throws Exception {
        List<String> tables = tablesOf(IT_SCHEMA);
        assertTrue(tables.contains("s1_idempotency_record"), "缺表：" + tables);
        assertTrue(tables.contains("s1_idempotency_failure_log"), "缺表：" + tables);

        for (String sql : loadMigration()) {
            jdbc.execute(sql);
        }

        assertEquals(tables, tablesOf(IT_SCHEMA), "重复执行迁移不应改变表结构清单");
    }

    @Test
    @DisplayName("同一幂等键插两行必失败：先插后写协议的地基就是这个主键")
    void duplicateKeyIsRejectedByDatabase() {
        seedRecord("EXEC-1:2", "SUCCEEDED");

        assertThrows(Exception.class, () -> seedRecord("EXEC-1:2", "SUCCEEDED"),
                "同键第二行必须被主键挡住，否则并发去重就只是口号");
        assertEquals(1, countOf("s1_idempotency_record"));
    }

    @Test
    @DisplayName("SUCCEEDED：真表读回来的响应就是当初存的那份")
    void succeededRoundTripsThroughRealTable() {
        seedRecord("EXEC-1:2", "SUCCEEDED");
        jdbc.update("UPDATE s1_idempotency_record SET response_json = ? WHERE idempotency_key = ?",
                "{\"waveId\":\"WV-9\"}", "EXEC-1:2");

        S1IdempotencyView view = lookupService.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_SUCCEEDED, view.getState());
        assertTrue(view.isFound());
        assertTrue(view.isFinalState());
        assertEquals("{\"waveId\":\"WV-9\"}", view.getResponseJson());
        assertEquals("j7", view.getServiceName());
        assertEquals("/outbound/s1/ops-start", view.getEndpoint());
        assertEquals("zhangsan", view.getActorId());
        assertEquals("hash-EXEC-1:2", view.getRequestHash());
    }

    @Test
    @DisplayName("COMMITTED_PENDING_RESP 在真库里是非终态、可重试")
    void pendingIsRetryableInRealTable() {
        seedRecord("EXEC-1:2", "COMMITTED_PENDING_RESP");

        S1IdempotencyView view = lookupService.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_COMMITTED_PENDING, view.getState());
        assertFalse(view.isFinalState());
        assertTrue(view.isRetryable());
    }

    @Test
    @DisplayName("COMPENSATED 在真库里是终态")
    void compensatedIsTerminalInRealTable() {
        seedRecord("comp:EXEC-1:2", "COMPENSATED");

        S1IdempotencyView view = lookupService.lookup("comp:EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_COMPENSATED, view.getState());
        assertTrue(view.isFinalState());
        assertFalse(view.isRetryable());
    }

    @Test
    @DisplayName("库里有、但代码不认识的状态：原样返回并转人工")
    void unknownStatusSurvivesRoundTrip() {
        seedRecord("EXEC-9:1", "SOMETHING_NEW");

        S1IdempotencyView view = lookupService.lookup("EXEC-9:1");

        assertEquals("SOMETHING_NEW", view.getState());
        assertFalse(view.isFinalState());
        assertFalse(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_HUMAN_REVIEW, view.getRetryAdvice());
    }

    @Test
    @DisplayName("表里查不到：NOT_FOUND 且可重试（已回滚 OR 仍在途）")
    void absentKeyIsNotFoundRetryable() {
        S1IdempotencyView view = lookupService.lookup("EXEC-NOT-THERE:1");

        assertEquals(S1IdempotencyView.STATE_NOT_FOUND, view.getState());
        assertFalse(view.isFound());
        assertTrue(view.isRetryable());
        assertEquals(S1IdempotencyView.ADVICE_RETRY_SAME_KEY, view.getRetryAdvice());
    }

    @Test
    @DisplayName("只有失败表有行：FAILED_TERMINAL，并把失败原因带出来")
    void failureLogOnlyIsTerminal() {
        jdbc.update("INSERT INTO s1_idempotency_failure_log"
                        + " (idempotency_key, service_name, endpoint, error_code, error_message)"
                        + " VALUES (?,?,?,?,?)",
                "EXEC-5:1", "msgmw", "/msgmw/s1/send", "S1_TEMPLATE_MISSING", "模板不存在");

        S1IdempotencyView view = lookupService.lookup("EXEC-5:1");

        assertEquals(S1IdempotencyView.STATE_FAILED_TERMINAL, view.getState());
        assertTrue(view.isFinalState());
        assertFalse(view.isRetryable());
        assertEquals("S1_TEMPLATE_MISSING", view.getFailureCode());
        assertEquals("模板不存在", view.getFailureMessage());
        assertEquals("msgmw", view.getServiceName());
    }

    @Test
    @DisplayName("两张表都有行：以幂等表为准")
    void recordWinsOverFailureLogInRealTables() {
        seedRecord("EXEC-1:2", "SUCCEEDED");
        jdbc.update("INSERT INTO s1_idempotency_failure_log"
                        + " (idempotency_key, service_name, endpoint, error_code, error_message)"
                        + " VALUES (?,?,?,?,?)",
                "EXEC-1:2", "j7", "/outbound/s1/ops-start", "OLD_FAIL", "上次失败过");

        S1IdempotencyView view = lookupService.lookup("EXEC-1:2");

        assertEquals(S1IdempotencyView.STATE_SUCCEEDED, view.getState());
        assertNull(view.getFailureCode());
    }

    @Test
    @DisplayName("带冒号的补偿键在真表里正常工作")
    void colonKeyWorks() {
        seedRecord("comp:EXEC-77:3", "COMPENSATED");

        assertEquals(S1IdempotencyView.STATE_COMPENSATED,
                lookupService.lookup("comp:EXEC-77:3").getState());
    }

    @Test
    @DisplayName("表被 DROP 后报能力不可用（503 语义），不是 NOT_FOUND")
    void droppedTableReportsUnavailable() throws Exception {
        jdbc.execute("DROP TABLE s1_idempotency_record");
        jdbc.execute("DROP TABLE s1_idempotency_failure_log");
        try {
            S1IdempotencyUnavailableException ex = assertThrows(S1IdempotencyUnavailableException.class,
                    () -> lookupService.lookup("EXEC-1:2"));
            assertTrue(ex.getMessage().contains(MIGRATION), "报错必须点名该跑哪个迁移脚本");
        } finally {
            for (String sql : loadMigration()) {
                jdbc.execute(sql);
            }
        }

        assertEquals(S1IdempotencyView.STATE_NOT_FOUND, lookupService.lookup("EXEC-1:2").getState(),
                "重建表后应立即恢复正常判定");
    }

    // ---------------------------------------------------------------- 数据与建库

    private static void seedRecord(String key, String status) {
        jdbc.update("INSERT INTO s1_idempotency_record"
                        + " (idempotency_key, service_name, endpoint, actor_id, request_hash, status)"
                        + " VALUES (?,?,?,?,?,?)",
                key, "j7", "/outbound/s1/ops-start", "zhangsan", "hash-" + key, status);
    }

    private static int countOf(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (Exception ex) {
            System.out.println("[IT] 连接失败：" + ex.getClass().getSimpleName() + ": " + ex.getMessage());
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
            return "unknown(" + ex.getMessage() + ")";
        }
    }

    private static void rebuildSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            st.execute("CREATE DATABASE " + IT_SCHEMA
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
            for (String sql : loadMigration()) {
                try {
                    st.execute(sql);
                } catch (Exception ex) {
                    throw new IllegalStateException("执行 " + MIGRATION + " 失败：" + sql, ex);
                }
            }
            List<String> created = tablesOf(conn, IT_SCHEMA);
            if (!created.contains("s1_idempotency_record")
                    || !created.contains("s1_idempotency_failure_log")) {
                throw new IllegalStateException("建表后 " + IT_SCHEMA + " 里没有预期的两张表：" + created);
            }
            System.out.println("[IT] 已按仓库迁移脚本在 " + IT_SCHEMA + " 建好：" + created);
        }
        List<String> zoWmsAfterDdl = snapshotZoWmsIdemTables();
        if (!zoWmsAfterDdl.equals(zoWmsTablesBefore)) {
            dropSchema();
            throw new IllegalStateException("建表期间 zo_wms 的 s1_idempotency* 表发生了变化（"
                    + zoWmsTablesBefore + " → " + zoWmsAfterDdl + "），已销毁临时 schema 并中止");
        }
    }

    private static List<String> tablesOf(String schema) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return tablesOf(conn, schema);
        }
    }

    private static List<String> tablesOf(Connection conn, String schema) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES "
                     + "WHERE TABLE_SCHEMA = '" + schema + "' ORDER BY TABLE_NAME")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        return tables;
    }

    /** 读仓库里的真实迁移脚本（唯一事实源），只把 USE 目标换成临时 schema。 */
    private static List<String> loadMigration() throws IOException {
        Path dir = findDbDir();
        Path file = dir.resolve(MIGRATION);
        StringBuilder sb = new StringBuilder();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        String ddl = sb.toString().replaceAll("(?i)USE\\s+`?zo_wms`?\\s*;", "USE " + IT_SCHEMA + ";");
        if (ddl.toLowerCase().contains("zo_wms")) {
            throw new IllegalStateException(MIGRATION + " 仍指向 zo_wms，拒绝执行（防止污染开发库）");
        }
        List<String> statements = new ArrayList<>();
        for (String part : ddl.split(";")) {
            if (!part.trim().isEmpty()) {
                statements.add(part.trim());
            }
        }
        return statements;
    }

    private static Path findDbDir() {
        Path path = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6 && path != null; i++, path = path.getParent()) {
            Path candidate = path.resolve("documents").resolve("02、项目需求").resolve("数据库");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 DDL 目录（documents/02、项目需求/数据库），user.dir="
                + System.getProperty("user.dir"));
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

    /** 开发库里 s1_idempotency* 表的清单，用来证明集成测试没碰它。 */
    private static List<String> snapshotZoWmsIdemTables() {
        List<String> tables = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES "
                     + "WHERE TABLE_SCHEMA = 'zo_wms' AND TABLE_NAME LIKE 's1\\_idempotency%'"
                     + " ORDER BY TABLE_NAME")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        } catch (Exception ex) {
            System.out.println("[IT] 读取 zo_wms 表清单失败：" + ex.getMessage());
        }
        return tables;
    }

    // ---------------------------------------------------------------- Spring 装配

    @Configuration
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = S1IdempotencyMapper.class, sqlSessionFactoryRef = "itSqlSessionFactory")
    static class ItConfig {

        @Bean
        public org.apache.ibatis.session.SqlSessionFactory itSqlSessionFactory(DataSource itDataSource)
                throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(itDataSource);
            return factory.getObject();
        }

        @Bean
        public PlatformTransactionManager transactionManager(DataSource itDataSource) {
            return new DataSourceTransactionManager(itDataSource);
        }
    }
}
