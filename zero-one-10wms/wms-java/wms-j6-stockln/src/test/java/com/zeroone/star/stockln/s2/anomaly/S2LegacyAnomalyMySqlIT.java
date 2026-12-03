package com.zeroone.star.stockln.s2.anomaly;

import com.zeroone.star.project.s2.anomaly.AnomalyRow;
import com.zeroone.star.project.s2.anomaly.S2LegacyAnomalyRepository;
import com.zeroone.star.project.s2.anomaly.S2LegacyAnomalyRepository.ScanResult;
import com.zeroone.star.project.s2.reservation.S2BinReservationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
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
 * F-122 历史待上架异常分流的真库用例。
 *
 * <p>每次在独立的 {@code s2_anom_it} 里重建夹具（只建被测列），跑完删库；
 * {@code -Ds2.anom.it.keepSchema=true} 可保留现场，{@code -Ds2.anom.it.host/port/user/password} 可换库。</p>
 */
class S2LegacyAnomalyMySqlIT {

    private static final String IT_SCHEMA = "s2_anom_it";
    private static final String MIGRATION = "migrate_s2_up_task.sql";

    private static final String HOST = System.getProperty("s2.anom.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.anom.it.port", "3306");
    private static final String USER = System.getProperty("s2.anom.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.anom.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private static DriverManagerDataSource dataSource;
    private static S2LegacyAnomalyRepository repository;
    private static TransactionTemplate transactionTemplate;

    @BeforeAll
    static void connect() {
        assumeTrue(canConnect(), "连不上 MySQL（" + HOST + ":" + PORT + "），跳过真库用例");
        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl(), USER, PASSWORD);
        repository = new S2LegacyAnomalyRepository(dataSource);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void clean() throws SQLException {
        execute("DELETE FROM " + IT_SCHEMA + ".wm_s2_legacy_up_anomaly");
        execute("DELETE FROM " + IT_SCHEMA + ".wm_in_qm_i");
        execute("DELETE FROM " + IT_SCHEMA + ".wm_to_up_goods");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (!Boolean.getBoolean("s2.anom.it.keepSchema") && canConnect()) {
            execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        }
    }

    private static void rebuildSchema() {
        execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        execute("CREATE DATABASE " + IT_SCHEMA + " DEFAULT CHARSET utf8mb4");
        for (String stmt : splitStatements(readMigration(MIGRATION))) {
            if (stmt.trim().isEmpty() || isSelect(stmt)) {
                continue;
            }
            executeInSchema(stmt.replace("`", ""));
        }
        for (String stmt : splitStatements(fixtureDdl())) {
            execute(stmt);
        }
    }

    /** 只建被测列；真实列集见 F-111 审计与 zo_wms 现状。 */
    private static String fixtureDdl() {
        return "CREATE TABLE IF NOT EXISTS " + IT_SCHEMA + ".wm_in_qm_i ("
                + " id VARCHAR(36) NOT NULL,"
                + " bin_sta VARCHAR(32) NULL,"
                + " base_goodscount VARCHAR(45) NULL,"
                + " PRIMARY KEY (id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;"
                + "CREATE TABLE IF NOT EXISTS " + IT_SCHEMA + ".wm_to_up_goods ("
                + " id VARCHAR(36) NOT NULL,"
                + " wm_to_up_id VARCHAR(36) NULL,"
                + " order_id_i VARCHAR(36) NULL,"
                + " base_goodscount VARCHAR(45) NULL,"
                + " PRIMARY KEY (id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;";
    }

    // ---------- 用例 ----------

    @Test
    @DisplayName("迁移件可重复执行：异常表 10 列")
    void migrationIsRerunnable() throws SQLException {
        for (String stmt : splitStatements(readMigration(MIGRATION))) {
            if (!stmt.trim().isEmpty() && !isSelect(stmt)) {
                executeInSchema(stmt.replace("`", ""));
            }
        }
        assertEquals(10, countColumns("wm_s2_legacy_up_anomaly"));
    }

    @Test
    @DisplayName("基数为 NULL 记 NULL_OR_INVALID_BASE_QTY，并带上关联上架行的行数与合计")
    void nullBaseIsRecorded() throws SQLException {
        insertQ("Q-NULL", "N", null);
        insertUp("U1", "Q-NULL", null, "3");
        insertUp("U2", "Q-NULL", null, "2");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, r.nullOrInvalidBaseQty());

        AnomalyRow row = repository.load("Q-NULL", S2LegacyAnomalyRepository.NULL_OR_INVALID_BASE_QTY);
        assertNotNull(row);
        assertNull(row.rawBaseGoodscount());
        assertEquals(2, row.upRowCount());
        assertEquals(0, new BigDecimal("5").compareTo(row.sumUpBaseQty()));
        assertEquals("N", row.binSta());
        assertFalse(row.resolved());
    }

    @Test
    @DisplayName("基数非数字或 <=0：只记第一条，不再算超量与状态不符")
    void invalidOrZeroBaseSkipsNumericChecks() throws SQLException {
        insertQ("Q-ABC", "Y", "abc");
        insertQ("Q-ZERO", "Y", "0");
        insertQ("Q-NEG", "Y", "-5");
        insertUp("U3", "Q-ABC", null, "99");
        insertUp("U4", "Q-ZERO", null, "99");
        insertUp("U5", "Q-NEG", null, "99");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(3, r.nullOrInvalidBaseQty());
        assertEquals(0, r.overShelved());
        assertEquals(0, r.statusYQtyMismatch());
        assertNull(repository.load("Q-ABC", S2LegacyAnomalyRepository.OVER_SHELVED));
        assertNull(repository.load("Q-ZERO", S2LegacyAnomalyRepository.STATUS_Y_QTY_MISMATCH));
    }

    @Test
    @DisplayName("上架量超过基数：记 OVER_SHELVED")
    void overShelvedIsRecorded() throws SQLException {
        insertQ("Q-OVER", "N", "10");
        insertUp("U6", "Q-OVER", null, "7");
        insertUp("U7", "Q-OVER", null, "5");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, r.overShelved());

        AnomalyRow row = repository.load("Q-OVER", S2LegacyAnomalyRepository.OVER_SHELVED);
        assertNotNull(row);
        assertEquals(2, row.upRowCount());
        assertEquals(0, new BigDecimal("12").compareTo(row.sumUpBaseQty()));
    }

    @Test
    @DisplayName("bin_sta='Y' 且合计不等于基数：记 STATUS_Y_QTY_MISMATCH")
    void statusYMismatchWhenSumDiffers() throws SQLException {
        insertQ("Q-Y", "Y", "10");
        insertUp("U8", "Q-Y", null, "8");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, r.statusYQtyMismatch());
        assertEquals(0, r.overShelved());
        assertNotNull(repository.load("Q-Y", S2LegacyAnomalyRepository.STATUS_Y_QTY_MISMATCH));
    }

    @Test
    @DisplayName("bin_sta='Y' 但没有任何关联上架行：也记 STATUS_Y_QTY_MISMATCH")
    void statusYMismatchWithoutUpRows() throws SQLException {
        insertQ("Q-Y-EMPTY", "Y", "10");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, r.statusYQtyMismatch());
        AnomalyRow row = repository.load("Q-Y-EMPTY", S2LegacyAnomalyRepository.STATUS_Y_QTY_MISMATCH);
        assertNotNull(row);
        assertEquals(0, row.upRowCount());
    }

    @Test
    @DisplayName("一致的行不产生任何异常")
    void consistentRowHasNoAnomaly() throws SQLException {
        insertQ("Q-OK", "Y", "10");
        insertUp("U9", null, "Q-OK", "10");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(0, r.total());
        assertNull(repository.load("Q-OK", S2LegacyAnomalyRepository.STATUS_Y_QTY_MISMATCH));
    }

    @Test
    @DisplayName("wm_to_up_id 为空时退回 order_id_i 关联")
    void linkageFallsBackToOrderIdI() throws SQLException {
        insertQ("Q-ORD", "N", "10");
        insertUp("U10", null, "Q-ORD", "11");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, r.overShelved());
        assertEquals(1, repository.load("Q-ORD", S2LegacyAnomalyRepository.OVER_SHELVED).upRowCount());
    }

    @Test
    @DisplayName("关联上架行数量非法：记 NULL_OR_INVALID_BASE_QTY，不参与数值比较")
    void invalidUpRowQuantityIsRecorded() throws SQLException {
        insertQ("Q-UPBAD", "N", "10");
        insertUp("U11", "Q-UPBAD", null, "abc");
        insertUp("U12", "Q-UPBAD", null, "3");

        ScanResult r = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, r.nullOrInvalidBaseQty());
        assertEquals(0, r.overShelved());
        assertNotNull(repository.load("Q-UPBAD", S2LegacyAnomalyRepository.NULL_OR_INVALID_BASE_QTY));
    }

    @Test
    @DisplayName("已人工裁定的行：重跑只刷新未裁定行，不覆盖 resolved_flag=1 的指标")
    void resolvedRowIsNotOverwritten() throws SQLException {
        insertQ("Q-FIX", "N", "10");
        insertUp("U13", "Q-FIX", null, "12");
        transactionTemplate.execute(s -> repository.detectAll());

        assertTrue(repository.markResolved("Q-FIX", S2LegacyAnomalyRepository.OVER_SHELVED, "tester", "已人工核对"));
        // 数据继续恶化：合计从 12 变 20，但该行已裁定，指标必须停在 12。
        insertUp("U14", "Q-FIX", null, "8");

        ScanResult rerun = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(0, rerun.total());
        AnomalyRow row = repository.load("Q-FIX", S2LegacyAnomalyRepository.OVER_SHELVED);
        assertTrue(row.resolved());
        assertEquals(0, new BigDecimal("12").compareTo(row.sumUpBaseQty()));
        // 已裁定行的指标也一并冻结：U14 让它本应变成 2 行 / 20，但必须停在 1 行 / 12。
        assertEquals(1, row.upRowCount());
    }

    @Test
    @DisplayName("重复扫描不新增行；缺表返 503")
    void rerunIsIdempotentAndMissingTableIs503() throws SQLException {
        insertQ("Q-RE", "N", "10");
        insertUp("U15", "Q-RE", null, "12");
        ScanResult first = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(1, first.total());
        ScanResult second = transactionTemplate.execute(s -> repository.detectAll());
        assertEquals(0, second.total());

        execute("DROP TABLE " + IT_SCHEMA + ".wm_s2_legacy_up_anomaly");
        try {
            S2BinReservationException e = assertThrows(S2BinReservationException.class,
                    () -> transactionTemplate.execute(s -> repository.detectAll()));
            assertEquals(503, e.httpStatus());
            assertEquals("LEGACY_ANOMALY_UNAVAILABLE", e.errorCode());
        } finally {
            for (String stmt : splitStatements(readMigration(MIGRATION))) {
                if (!stmt.trim().isEmpty() && !isSelect(stmt)) {
                    executeInSchema(stmt.replace("`", ""));
                }
            }
        }
    }

    // ---------- 夹具与工具 ----------

    private static void insertQ(String id, String binSta, String base) throws SQLException {
        try (Connection c = open();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + IT_SCHEMA + ".wm_in_qm_i (id, bin_sta, base_goodscount) VALUES (?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, binSta);
            ps.setString(3, base);
            ps.executeUpdate();
        }
    }

    private static void insertUp(String id, String wmToUpId, String orderIdI, String base) throws SQLException {
        try (Connection c = open();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + IT_SCHEMA + ".wm_to_up_goods "
                             + "(id, wm_to_up_id, order_id_i, base_goodscount) VALUES (?,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, wmToUpId);
            ps.setString(3, orderIdI);
            ps.setString(4, base);
            ps.executeUpdate();
        }
    }

    private static int countColumns(String table) throws SQLException {
        try (Connection c = open();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setString(1, IT_SCHEMA);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(baseUrl() + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private static String baseUrl() {
        return "jdbc:mysql://" + HOST + ":" + PORT + "/";
    }

    private static String schemaUrl() {
        return baseUrl() + IT_SCHEMA + PARAMS;
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
    }

    private static void execute(String sql) {
        executeOn(baseUrl() + PARAMS, sql);
    }

    /** 迁移件里的建表语句没有库名前缀，必须连到被测库上执行。 */
    private static void executeInSchema(String sql) {
        executeOn(schemaUrl(), sql);
    }

    private static void executeOn(String url, String sql) {
        try (Connection c = DriverManager.getConnection(url, USER, PASSWORD);
             Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行失败: " + sql + " -> " + e.getMessage(), e);
        }
    }

    private static boolean isSelect(String sql) {
        return sql.trim().toUpperCase().startsWith("SELECT");
    }

    private static List<String> splitStatements(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String rawLine : sql.split("\n")) {
            String line = rawLine.trim();
            if (line.startsWith("--") || line.isEmpty()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        List<String> out = new ArrayList<>();
        for (String chunk : sb.toString().split(";")) {
            String stmt = chunk.trim();
            if (!stmt.isEmpty()) {
                out.add(stmt);
            }
        }
        return out;
    }

    private static String readMigration(String fileName) {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            Path candidate = dir.resolve("documents").resolve("02、项目需求").resolve("数据库").resolve(fileName);
            if (Files.isRegularFile(candidate)) {
                try {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    throw new IllegalStateException("读迁移件失败: " + candidate, e);
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到迁移件: " + fileName);
    }
}
