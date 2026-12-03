package com.zeroone.star.stockln.s2.uptask;

import com.zeroone.star.project.s2.uptask.UpTaskException;
import com.zeroone.star.project.s2.uptask.UpTaskStatus;
import com.zeroone.star.project.s2.uptask.WmUpTaskDraft;
import com.zeroone.star.project.s2.uptask.WmUpTaskRepository;
import com.zeroone.star.project.s2.uptask.WmUpTaskRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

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
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code wm_up_task} 真库集成用例（MySQL 8.0.20，独立 schema {@code s2_uptask_it}）。
 *
 * <p>
 * 只建在被测 schema 里，跑完即删；开发库 {@code zo_wms} 只在开始前拍一次快照、
 * 结束时断言没被动过。连接参数与 S1 的 IT 同款，可用
 * {@code -Ds2.uptask.it.host/port/user/password} 覆盖。
 * </p>
 */
class WmUpTaskMySqlIT {

    private static final String IT_SCHEMA = "s2_uptask_it";
    private static final String MIGRATION = "migrate_s2_up_task.sql";

    private static final String HOST = System.getProperty("s2.uptask.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.uptask.it.port", "3306");
    private static final String USER = System.getProperty("s2.uptask.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.uptask.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                    + "&connectTimeout=5000&socketTimeout=30000";

    private static String serverUrl;
    private static String schemaUrl;
    private static WmUpTaskRepository repository;
    private static int zoWmsUpTaskTablesBefore;

    @BeforeAll
    static void setUpClass() throws Exception {
        serverUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS;
        schemaUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS;

        assumeTrue(canConnect(), "连不上 MySQL " + HOST + ":" + PORT + "，跳过真库用例");

        zoWmsUpTaskTablesBefore = countS2TablesInZoWms();
        rebuildSchema();
        repository = new WmUpTaskRepository(new DriverManagerDataSource(schemaUrl, USER, PASSWORD));
        System.out.println("[IT] MySQL " + version() + "，schema=" + IT_SCHEMA);
    }

    @AfterAll
    static void tearDownClass() throws Exception {
        if (repository == null) {
            return;
        }
        assertEquals(zoWmsUpTaskTablesBefore, countS2TablesInZoWms(),
                "真库用例不得在开发库 zo_wms 留下 wm_up_task / wm_s2_legacy_up_anomaly");
        if (!Boolean.getBoolean("s2.uptask.it.keepSchema")) {
            try (Connection conn = DriverManager.getConnection(serverUrl, USER, PASSWORD);
                 Statement st = conn.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + IT_SCHEMA + "`");
            }
        }
    }

    @BeforeEach
    void cleanTable() throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE wm_up_task");
            st.execute("TRUNCATE TABLE wm_s2_legacy_up_anomaly");
        }
    }

    // ---------------------------------------------------------------- 迁移件

    @Test
    @DisplayName("迁移件可重复执行，两张表列数与主键符合 §2.4")
    void migrationIsRerunnable() throws Exception {
        applyStatements(readMigration());
        assertEquals(26, columnCount("wm_up_task"));
        assertEquals(10, columnCount("wm_s2_legacy_up_anomaly"));
        List<String> anomalyPk = primaryKeyColumns("wm_s2_legacy_up_anomaly");
        assertEquals(2, anomalyPk.size());
        assertEquals("wm_in_qm_i_id", anomalyPk.get(0));
        assertEquals("anomaly_type", anomalyPk.get(1));
    }

    // ---------------------------------------------------------------- 创建

    @Test
    @DisplayName("同一幂等键重复创建返回同一个 task_id，库里只有一行")
    void createIsIdempotent() throws Exception {
        String first = repository.create(draft("idem-A"));
        String second = repository.create(draft("idem-A"));
        assertEquals(first, second);
        assertEquals(1, countRows("SELECT COUNT(*) FROM wm_up_task"));
    }

    @Test
    @DisplayName("创建后的默认值：CREATED / version 1 / REAL / 已上架 0")
    void createAppliesDefaults() throws Exception {
        String taskId = repository.create(draft("idem-B"));
        WmUpTaskRow row = repository.find(taskId).orElseThrow(IllegalStateException::new);
        assertEquals(UpTaskStatus.CREATED, row.status());
        assertEquals(1, row.version());
        assertEquals(0, row.shelvedQty().compareTo(BigDecimal.ZERO));
        assertEquals("W01", row.warehouseCode());
        assertEquals("QMI-1", row.wmInQmIId());
        assertNotNull(row.updatedAt());
    }

    @Test
    @DisplayName("总量为 0 在写库前就被拒，库里不留行")
    void createRejectsNonPositiveQty() throws Exception {
        WmUpTaskDraft draft = WmUpTaskDraft.required("idem-C", "NOTICE-1", "QMI-1", "C01", "G01", "EA",
                BigDecimal.ZERO);
        UpTaskException ex = assertThrows(UpTaskException.class, () -> repository.create(draft));
        assertEquals("UP_TASK_QTY_NOT_POSITIVE", ex.errorCode());
        assertEquals(0, countRows("SELECT COUNT(*) FROM wm_up_task"));
    }

    // ---------------------------------------------------------------- 状态流转

    @Test
    @DisplayName("带版本的条件更新：正常前进一次，再用旧版本号前进失败")
    void transitionGuardsVersion() throws Exception {
        String taskId = repository.create(draft("idem-D"));
        assertTrue(repository.transition(taskId, UpTaskStatus.CREATED, UpTaskStatus.RESERVED, 1));
        assertEquals(UpTaskStatus.RESERVED, repository.find(taskId).orElseThrow(IllegalStateException::new).status());
        assertFalse(repository.transition(taskId, UpTaskStatus.CREATED, UpTaskStatus.RESERVED, 1));
    }

    @Test
    @DisplayName("非法跃迁在落库前被拒，状态保持不变")
    void transitionRejectsIllegalEdge() throws Exception {
        String taskId = repository.create(draft("idem-E"));
        UpTaskException ex = assertThrows(UpTaskException.class,
                () -> repository.transition(taskId, UpTaskStatus.CREATED, UpTaskStatus.COMPLETED, 1));
        assertEquals("UP_TASK_ILLEGAL_TRANSITION", ex.errorCode());
        assertEquals(400, ex.httpStatus());
        assertEquals(UpTaskStatus.CREATED, repository.find(taskId).orElseThrow(IllegalStateException::new).status());
    }

    // ---------------------------------------------------------------- 上架数量

    @Test
    @DisplayName("上架数量可累加，且每次都会推进 version")
    void recordShelvedAccumulates() throws Exception {
        String taskId = repository.create(draft("idem-F"));
        assertTrue(repository.recordShelved(taskId, new BigDecimal("3"), 1));
        assertTrue(repository.recordShelved(taskId, new BigDecimal("4"), 2));
        WmUpTaskRow row = repository.find(taskId).orElseThrow(IllegalStateException::new);
        assertEquals(0, row.shelvedQty().compareTo(new BigDecimal("7")));
        assertEquals(3, row.version());
    }

    @Test
    @DisplayName("超过任务总量被拒成 409，库里数量不动")
    void recordShelvedRejectsOverflow() throws Exception {
        String taskId = repository.create(draft("idem-G"));
        UpTaskException ex = assertThrows(UpTaskException.class,
                () -> repository.recordShelved(taskId, new BigDecimal("11"), 1));
        assertEquals("UP_TASK_OVER_SHELVED", ex.errorCode());
        assertEquals(409, ex.httpStatus());
        assertEquals(0, repository.find(taskId).orElseThrow(IllegalStateException::new)
                .shelvedQty().compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("DDL 的 CHECK 兜住绕过仓储的直写（MySQL 3819）")
    void ddlCheckRejectsDirectInsert() throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO wm_up_task (task_id, idempotency_key, im_notice_id, wm_in_qm_i_id,"
                             + " cus_code, goods_id, base_unit, total_qty, shelved_qty)"
                             + " VALUES ('T-RAW','IDEM-RAW','N-1','Q-1','C01','G01','EA', 10, 11)")) {
            SQLException ex = assertThrows(SQLException.class, ps::executeUpdate);
            assertEquals(3819, ex.getErrorCode(), "应为 CHECK 约束违例，实际: " + ex.getMessage());
        }
    }

    // ---------------------------------------------------------------- 读口

    @Test
    @DisplayName("listOpen 只返回未终结任务")
    void listOpenExcludesTerminal() throws Exception {
        String open = repository.create(draft("idem-H"));
        String cancelled = repository.create(draft("idem-I"));
        assertTrue(repository.transition(cancelled, UpTaskStatus.CREATED, UpTaskStatus.CANCELLED, 1));

        List<WmUpTaskRow> rows = repository.listOpen("W01", 50);
        assertEquals(1, rows.size());
        assertEquals(open, rows.get(0).taskId());
    }

    // ---------------------------------------------------------------- 夹具

    private static WmUpTaskDraft draft(String idempotencyKey) {
        return WmUpTaskDraft.required(idempotencyKey, "NOTICE-1", "QMI-1", "C01", "G01", "EA",
                new BigDecimal("10"));
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(serverUrl, USER, PASSWORD)) {
            return true;
        } catch (SQLException e) {
            System.out.println("[IT] 跳过：连不上 MySQL " + HOST + ":" + PORT + " -> " + e.getMessage());
            return false;
        }
    }

    private static String version() {
        try (Connection conn = DriverManager.getConnection(serverUrl, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT VERSION()")) {
            return rs.next() ? rs.getString(1) : "unknown";
        } catch (SQLException e) {
            return "unknown";
        }
    }

    private static int countS2TablesInZoWms() throws SQLException {
        try (Connection conn = DriverManager.getConnection(serverUrl.replace("/" + PARAMS, "/zo_wms" + PARAMS),
                USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.tables"
                             + " WHERE table_schema = 'zo_wms'"
                             + " AND table_name IN ('wm_up_task','wm_s2_legacy_up_anomaly')")) {
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static void rebuildSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(serverUrl, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + IT_SCHEMA + "`");
            st.execute("CREATE DATABASE `" + IT_SCHEMA + "` CHARACTER SET utf8mb4");
        }
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD)) {
            applyStatements(conn, readMigration());
        }
    }

    private static int columnCount(String table) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.columns"
                             + " WHERE table_schema = ? AND table_name = ?")) {
            ps.setString(1, IT_SCHEMA);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static List<String> primaryKeyColumns(String table) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT column_name FROM information_schema.key_column_usage"
                             + " WHERE table_schema = ? AND table_name = ? AND constraint_name = 'PRIMARY'"
                             + " ORDER BY ordinal_position")) {
            ps.setString(1, IT_SCHEMA);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> columns = new ArrayList<>();
                while (rs.next()) {
                    columns.add(rs.getString(1));
                }
                return columns;
            }
        }
    }

    private static int countRows(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static void applyStatements(String script) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD)) {
            applyStatements(conn, script);
        }
    }

    private static void applyStatements(Connection conn, String script) throws SQLException {
        for (String statement : splitStatements(script)) {
            try (Statement st = conn.createStatement()) {
                st.execute(statement);
            }
        }
    }

    private static String readMigration() throws Exception {
        String relative = "documents/02、项目需求/数据库/" + MIGRATION;
        Path cursor = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (cursor != null) {
            Path candidate = cursor.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("找不到迁移件：" + relative + "（user.dir="
                + System.getProperty("user.dir") + "）");
    }

    private static List<String> splitStatements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : script.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                out.add(current.toString().trim());
                current.setLength(0);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            out.add(tail);
        }
        return out;
    }
}
