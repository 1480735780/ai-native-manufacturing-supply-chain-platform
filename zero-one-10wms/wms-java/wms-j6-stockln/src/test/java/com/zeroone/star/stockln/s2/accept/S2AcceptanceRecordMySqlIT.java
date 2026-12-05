package com.zeroone.star.stockln.s2.accept;

import com.zeroone.star.project.s2.accept.AcceptanceRecordRepository;
import com.zeroone.star.project.s2.accept.AcceptanceRecordRow;
import com.zeroone.star.project.s2.accept.LotChannelPolicyRepository;
import com.zeroone.star.project.s2.accept.LotChannelPolicyRow;
import com.zeroone.star.project.s2.accept.S2AcceptException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真库验证 {@code wm_s2_acceptance_record} / {@code wm_lot_channel_policy} 的落表形态与守卫。
 *
 * <p>用独立 schema，默认不碰开发库；连不上则跳过并保持「未验证」，不制造假绿。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S2AcceptanceRecordMySqlIT {

    private static final String IT_SCHEMA = "s2_acc_it";
    private static final String MIGRATION = "migrate_s2_acceptance.sql";

    private static final String HOST = System.getProperty("s2.acc.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.acc.it.port", "3306");
    private static final String USER = System.getProperty("s2.acc.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.acc.it.password", "123456");
    private static final String BASE_URL = "jdbc:mysql://" + HOST + ":" + PORT + "/";
    private static final String PARAMS = "?useSSL=false&allowPublicKeyRetrieval=true"
            + "&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private AcceptanceRecordRepository recordRepository;
    private LotChannelPolicyRepository policyRepository;
    private DriverManagerDataSource dataSource;

    @BeforeAll
    void setUpSchema() throws Exception {
        assumeTrue(canConnect(), "dev MySQL 不可达，跳过真库用例（保持未验证）");
        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl(), USER, PASSWORD);
        recordRepository = new AcceptanceRecordRepository(dataSource);
        policyRepository = new LotChannelPolicyRepository(dataSource);
    }

    @BeforeEach
    void cleanTables() throws SQLException {
        execute("DELETE FROM wm_s2_acceptance_record");
        execute("DELETE FROM wm_lot_channel_policy");
    }

    @AfterAll
    void tearDown() {
        if (System.getProperty("s2.acc.it.keepSchema") != null || dataSource == null) {
            return;
        }
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD)) {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            }
        } catch (SQLException e) {
            System.out.println("[IT] 清理夹具库失败（不影响结论）: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("迁移件可重复执行，且两张表的列数分别为 47 / 17")
    void migrationIsRerunnable() throws SQLException {
        runMigration(schemaUrl());
        runMigration(schemaUrl());
        assertEquals(47, countColumns("wm_s2_acceptance_record"));
        assertEquals(17, countColumns("wm_lot_channel_policy"));
    }

    @Test
    @DisplayName("落一条决策单元后可按幂等键回读到规则格与分区结果")
    void insertThenFindByKey() {
        recordRepository.insert(record("idem-1", "B-05", "GREEN"));
        assertEquals(1L, recordRepository.count());

        String[] found = recordRepository.findRuleCell("idem-1");
        assertNotNull(found);
        assertEquals("B-05", found[0]);
        assertEquals("GREEN", found[1]);
        assertNull(recordRepository.findRuleCell("nope"));
    }

    @Test
    @DisplayName("重复幂等键：同内容回放既有行，不同内容才 409")
    void duplicateIdempotencyKeyRejected() {
        String first = recordRepository.insert(record("idem-dup", "B-05", "GREEN"));

        // 契约 §4 取代了「撞键一律 409」：同一次决策的重复投递必须可视作重放
        String replayed = recordRepository.insert(record("idem-dup", "B-05", "GREEN"));
        assertEquals(first, replayed, "重放必须返回既有行的 record_id");
        assertEquals(1L, recordRepository.count());

        S2AcceptException e = assertThrows(S2AcceptException.class,
                () -> recordRepository.insert(record("idem-dup", "B-07", "RED_REJECT")));
        assertEquals(409, e.httpStatus());
        assertEquals("DUPLICATE_IDEMPOTENCY_KEY", e.errorCode());
        assertTrue(e.getMessage().contains("B-05") && e.getMessage().contains("B-07"),
                "冲突错误体必须同时带旧码与新码: " + e.getMessage());
        assertEquals(1L, recordRepository.count());
    }

    @Test
    @DisplayName("accept_qty 为 0 触发 chk_acc_qty_pos，返回 409")
    void zeroQtyRejected() {
        AcceptanceRecordRow row = record("idem-zero", "B-05", "GREEN");
        row.setAcceptQty(BigDecimal.ZERO);
        S2AcceptException e = assertThrows(S2AcceptException.class, () -> recordRepository.insert(row));
        assertEquals(409, e.httpStatus());
        assertEquals("ACCEPT_RECORD_CHECK_VIOLATION", e.errorCode());
    }

    @Test
    @DisplayName("同托盘重复落标只更新一行，version 递增")
    void lotPolicyUpsertsInPlace() throws SQLException {
        String first = policyRepository.upsert(policy("ALL", false));
        String second = policyRepository.upsert(policy("ALL,JD", false));
        assertEquals(first, second);

        LotChannelPolicyRow stored = policyRepository.find("W01", "C01", "G01", "LOT-1",
                "2026-11-23", "A-01-01", "PLT-1");
        assertNotNull(stored);
        assertEquals("ALL,JD", stored.getAllowedChannels());
        assertEquals(2, stored.getVersion());
        assertEquals(1L, scalar("SELECT COUNT(*) FROM wm_lot_channel_policy"));
    }

    @Test
    @DisplayName("特采隔离标未锚定托盘或库位时被 chk_special_isolation_anchor 拒绝")
    void specialFlagRequiresAnchor() {
        LotChannelPolicyRow row = policy("JD", true);
        row.setPalletId("");
        row.setLocationCode("");
        S2AcceptException e = assertThrows(S2AcceptException.class, () -> policyRepository.upsert(row));
        assertEquals(409, e.httpStatus());
        assertEquals("LOT_POLICY_CHECK_VIOLATION", e.errorCode());
    }

    // ---------- 夹具 ----------

    private AcceptanceRecordRow record(String idemKey, String ruleCell, String zone) {
        return AcceptanceRecordRow.builder()
                .recordId("REC-" + idemKey)
                .idempotencyKey(idemKey)
                .warehouseCode("W01")
                .imNoticeId("IM-1")
                .imNoticeItemId("IM-1-1")
                .cusCode("C01")
                .supCode("SUP-1")
                .goodsId("G01")
                .goodsBatch("LOT-1")
                .proDataRaw("2026-11-23")
                .proDataNorm(LocalDate.of(2026, 11, 23))
                .proSource("MANUAL")
                .palletId("PLT-1")
                .qcConclusion("GOOD")
                .recDegRaw("-19")
                .recDegCelsius(new BigDecimal("-19.0"))
                .goodsUnit("件")
                .baseUnit("件")
                .acceptQty(new BigDecimal("10.000"))
                .baseAcceptQty(new BigDecimal("10.000"))
                .targetMainChannel("MAIN")
                .netRatioMain(new BigDecimal("0.7000"))
                .channelEvalJson("{\"MAIN\":0.7,\"JD\":0.8}")
                .missingFieldsJson("[]")
                .ruleCellCode(ruleCell)
                .zoneResult(zone)
                .configHash("hash-1")
                .operatorId("u-test")
                .createdAt(LocalDateTime.now())
                .build();
    }

    private LotChannelPolicyRow policy(String channels, boolean special) {
        return LotChannelPolicyRow.builder()
                .warehouseCode("W01")
                .cusCode("C01")
                .goodsId("G01")
                .goodsBatch("LOT-1")
                .proData("2026-11-23")
                .locationCode("A-01-01")
                .palletId("PLT-1")
                .proSource("MANUAL")
                .allowedChannels(channels)
                .blockedChannels("[]")
                .specialAcceptFlag(special)
                .sourceRecordId("REC-idem-1")
                .build();
    }

    // ---------- schema 工具 ----------

    private boolean canConnect() {
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD)) {
            return conn.isValid(3);
        } catch (SQLException e) {
            return false;
        }
    }

    private void rebuildSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            st.execute("CREATE DATABASE " + IT_SCHEMA + " DEFAULT CHARACTER SET utf8mb4");
        }
        runMigration(schemaUrl());
    }

    private void runMigration(String url) {
        for (String statement : splitStatements(readMigration())) {
            executeOn(url, statement);
        }
    }

    private String readMigration() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("documents").resolve("02、项目需求").resolve("数据库").resolve(MIGRATION);
            if (Files.exists(candidate)) {
                try {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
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
