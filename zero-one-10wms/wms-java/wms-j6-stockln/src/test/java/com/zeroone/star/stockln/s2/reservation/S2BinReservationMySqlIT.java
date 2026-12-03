package com.zeroone.star.stockln.s2.reservation;
import com.zeroone.star.project.s2.reservation.BinReservationCommand;
import com.zeroone.star.project.s2.reservation.BinReservationKind;
import com.zeroone.star.project.s2.reservation.BinReservationRow;
import com.zeroone.star.project.s2.reservation.BinReservationStatus;
import com.zeroone.star.project.s2.reservation.S2BinReservationException;
import com.zeroone.star.project.s2.reservation.S2BinReservationRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.sql.Timestamp;
import java.time.LocalDateTime;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * {@code wm_bin_reservation} 的真库用例（S2-M0b 预研）。
 *
 * <p>要证明的东西只有四条，其余都是重复：生成列 + 唯一键真的挡得住重复活跃预占、
 * 释放后能重新占、过期扫描真的按 kind 选列、缺表时退化成 503 而不是 500。</p>
 *
 * <p>用独立 schema {@code s2_binres_it}，默认跑完即删；排障时加
 * {@code -Ds2.binres.it.keepSchema=true} 保留。连接参数与 S1/F-115 的 IT 保持一套，
 * 避免同机多套口径。</p>
 */
class S2BinReservationMySqlIT {

    private static final String IT_SCHEMA = "s2_binres_it";
    private static final String MIGRATION = "migrate_s2_bin_reservation.sql";

    private static final String HOST = System.getProperty("s2.binres.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.binres.it.port", "3306");
    private static final String USER = System.getProperty("s2.binres.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.binres.it.password", "123456");
    private static final String PARAMS = "?useSSL=false&allowPublicKeyRetrieval=true"
            + "&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
            + "&connectTimeout=5000&socketTimeout=30000";

    private static String serverUrl;
    private static String schemaUrl;
    private static DataSource dataSource;
    private static S2BinReservationRepository repository;

    @BeforeAll
    static void setUpAll() throws Exception {
        serverUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS;
        schemaUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS;
        assumeTrue(canConnect(), "连不上 MySQL " + HOST + ":" + PORT + "，跳过真库用例");
        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl, USER, PASSWORD);
        repository = new S2BinReservationRepository(dataSource);
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (dataSource == null || Boolean.getBoolean("s2.binres.it.keepSchema")) {
            return;
        }
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        }
    }

    @BeforeEach
    void cleanTable() throws Exception {
        // 只清数据，不重建表：重建会把 DDL 的「可重复执行」验证掩盖掉。
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM " + IT_SCHEMA + ".wm_bin_reservation");
        }
    }

    @Test
    @DisplayName("迁移件可重复执行：26 列，生成列恰 1 个")
    void migrationIsRerunnable() throws Exception {
        applyStatements(readMigration());
        applyStatements(readMigration());

        assertEquals(26, countInt("SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = '" + IT_SCHEMA + "' AND TABLE_NAME = 'wm_bin_reservation'"));
        assertEquals(1, countInt("SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = '" + IT_SCHEMA + "' AND TABLE_NAME = 'wm_bin_reservation' "
                + "AND GENERATION_EXPRESSION <> '' "));
    }

    @Test
    @DisplayName("预占写入后是 PENDING_CAPACITY、版本 1，数量与用途原样落库")
    void reserveCreatesPendingRow() {
        String id = repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build());
        BinReservationRow row = repository.load(id);

        assertNotNull(row);
        assertEquals(BinReservationStatus.PENDING_CAPACITY, row.status());
        assertEquals(BinReservationKind.PUTAWAY, row.kind());
        assertEquals(1L, row.version());
        assertEquals(0, new BigDecimal("12").compareTo(row.qty()));
        assertEquals("W01", row.warehouseCode());
        assertEquals("", row.palletId());
    }

    @Test
    @DisplayName("同槽位重复活跃预占被唯一键挡住，报 409 而不是 500")
    void duplicateActiveReservationRejected() {
        repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build());

        S2BinReservationException e = assertThrows(S2BinReservationException.class,
                () -> repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build()));
        assertEquals(409, e.httpStatus());
        assertEquals("RESERVATION_CONFLICT", e.errorCode());
        assertTrue(e.getMessage().contains("K01-A-01"), "冲突信息应带槽位: " + e.getMessage());
    }

    @Test
    @DisplayName("同槽位不同用途可以并存：唯一键把 reservation_kind 也算进去了")
    void differentKindSameSlotAllowed() {
        String a = repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build());
        String b = repository.reserve(command("QA-1", BinReservationKind.QUARANTINE_HOLD).build());

        assertNotNull(repository.load(a));
        assertNotNull(repository.load(b));
    }

    @Test
    @DisplayName("释放后可以重新预占同槽位：active_flag 变 NULL，唯一键不再冲突")
    void reserveAfterReleaseSucceeds() {
        String first = repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build());
        assertTrue(repository.release(first));
        assertEquals(BinReservationStatus.RELEASED, repository.load(first).status());

        String second = repository.reserve(command("UP-2", BinReservationKind.PUTAWAY).build());
        assertNotNull(second);
        assertEquals(BinReservationStatus.RELEASED, repository.load(first).status());
        assertEquals(BinReservationStatus.PENDING_CAPACITY, repository.load(second).status());
    }

    @Test
    @DisplayName("重复释放返回 false，不会把 RELEASED 再 +1 版本")
    void releaseIsIdempotent() {
        String id = repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build());
        assertTrue(repository.release(id));
        assertTrue(!repository.release(id));
        assertEquals(2L, repository.load(id).version(), "只应被第一 release 加一次版本");
    }

    @Test
    @DisplayName("过期扫描：常规 kind 只看 expires_at")
    void sweepExpiresRegularByExpiresAt() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        insertRaw("R1", "REG-1", BinReservationKind.PUTAWAY, "PENDING_CAPACITY",
                now.minusHours(2), now.plusDays(1));

        assertEquals(1, repository.expireSweep(now, 10));
        assertEquals(BinReservationStatus.EXPIRED, repository.load("R1").status());
    }

    @Test
    @DisplayName("过期扫描：隔离类到期早、max_hold_until 未到，不得回收")
    void sweepIgnoresExpiresAtForHoldKinds() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        insertRaw("H1", "HOLD-1", BinReservationKind.QUARANTINE_HOLD, "ACTIVE",
                now.minusHours(48), now.plusHours(12));

        assertEquals(0, repository.expireSweep(now, 10), "隔离类不该按 expires_at 回收");
        assertEquals(BinReservationStatus.ACTIVE, repository.load("H1").status());

        assertEquals(1, repository.expireSweep(now.plusHours(13), 10));
        assertEquals(BinReservationStatus.EXPIRED, repository.load("H1").status());
    }

    @Test
    @DisplayName("过期扫描：常规行即使 max_hold_until 已过，也只认 expires_at")
    void sweepDoesNotUseHoldColumnForRegularKinds() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        insertRaw("P1", "PUT-1", BinReservationKind.PUTAWAY, "ACTIVE",
                now.plusHours(4), now.minusHours(1));

        assertEquals(0, repository.expireSweep(now, 10));
        assertEquals(BinReservationStatus.ACTIVE, repository.load("P1").status());
    }

    @Test
    @DisplayName("过期扫描遵守单轮上限")
    void sweepRespectsLimit() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        for (int i = 1; i <= 3; i++) {
            insertRaw("L" + i, "LIM-" + i, BinReservationKind.PUTAWAY, "ACTIVE",
                    now.minusHours(1), now.plusDays(1));
        }
        assertEquals(2, repository.expireSweep(now, 2));
        assertEquals(1, repository.expireSweep(now, 2));
    }

    @Test
    @DisplayName("表不存在时降级为 503，业务不会看到裸 SQLException")
    void missingTableIs503() throws Exception {
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE " + IT_SCHEMA + ".wm_bin_reservation");
        }
        try {
            S2BinReservationException e = assertThrows(S2BinReservationException.class,
                    () -> repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build()));
            assertEquals(503, e.httpStatus());
            assertEquals("BIN_RESERVATION_UNAVAILABLE", e.errorCode());
        } finally {
            applyStatements(readMigration());
        }
    }

    @Test
    @DisplayName("findActiveId 只认活跃行：释放后查不到")
    void findActiveIdIgnoresTerminalRows() {
        String id = repository.reserve(command("UP-1", BinReservationKind.PUTAWAY).build());
        assertEquals(id, repository.findActiveId("W01", "UP-1", "K01-A-01", "", BinReservationKind.PUTAWAY));

        repository.release(id);
        assertNull(repository.findActiveId("W01", "UP-1", "K01-A-01", "", BinReservationKind.PUTAWAY));
    }

    private static BinReservationCommand.Builder command(String holder, BinReservationKind kind) {
        LocalDateTime now = LocalDateTime.now();
        // 隔离/移库等待类要求两列同值（validate 强校验），常规类 max_hold_until 只是占位。
        LocalDateTime expiresAt = now.plusHours(2);
        LocalDateTime maxHoldUntil = kind.holdUntilOnly() ? expiresAt : now.plusDays(2);
        return BinReservationCommand.builder()
                .holderId(holder)
                .kind(kind)
                .locationCode("K01-A-01")
                .cusCode("C001")
                .goodsId("G001")
                .qty(new BigDecimal("12"))
                .reservedBy("it")
                .expiresAt(expiresAt)
                .maxHoldUntil(maxHoldUntil);
    }

    /** 绕过 validate 直接落一条历史行（要造「已过期但仍是活跃态」的数据只能这样）。 */
    private static void insertRaw(String id, String holder, BinReservationKind kind, String status,
                                  LocalDateTime expiresAt, LocalDateTime maxHoldUntil) throws SQLException {
        String sql = "INSERT INTO " + IT_SCHEMA + ".wm_bin_reservation "
                + "(id, warehouse_code, location_code, cus_code, holder_id, reservation_kind, pallet_id, "
                + "goods_id, goods_batch, pro_data, qty, pallet_count, volume_cm3, weight_kg, status, "
                + "reserved_by, expires_at, max_hold_until) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, id);
            ps.setString(i++, "W01");
            ps.setString(i++, "K01-A-01");
            ps.setString(i++, "C001");
            ps.setString(i++, holder);
            ps.setString(i++, kind.name());
            ps.setString(i++, "");
            ps.setString(i++, "G001");
            ps.setString(i++, "");
            ps.setString(i++, "");
            ps.setBigDecimal(i++, new BigDecimal("5"));
            ps.setInt(i++, 1);
            ps.setBigDecimal(i++, BigDecimal.ZERO);
            ps.setBigDecimal(i++, BigDecimal.ZERO);
            ps.setString(i++, status);
            ps.setString(i++, "it");
            ps.setTimestamp(i++, Timestamp.valueOf(expiresAt));
            ps.setTimestamp(i, Timestamp.valueOf(maxHoldUntil));
            ps.executeUpdate();
        }
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(serverUrl, USER, PASSWORD);
    }

    private static boolean canConnect() {
        try (Connection c = DriverManager.getConnection(serverUrl, USER, PASSWORD)) {
            return c.isValid(3);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void rebuildSchema() throws Exception {
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            s.execute("CREATE DATABASE " + IT_SCHEMA
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        applyStatements(readMigration());
    }

    private static void applyStatements(String script) throws SQLException {
        try (Connection c = DriverManager.getConnection(schemaUrl, USER, PASSWORD)) {
            for (String stmt : splitStatements(script)) {
                if (stmt.trim().isEmpty() || isSelect(stmt)) {
                    continue;
                }
                try (Statement s = c.createStatement()) {
                    s.execute(stmt);
                }
            }
        }
    }

    private static boolean isSelect(String stmt) {
        String head = stmt.trim().toUpperCase();
        return head.startsWith("SELECT") || head.startsWith("WITH");
    }

    private static String readMigration() throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            Path candidate = current.resolve("documents").resolve("02、项目需求")
                    .resolve("数据库").resolve(MIGRATION);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到迁移件 " + MIGRATION + "（从 "
                + System.getProperty("user.dir") + " 向上查找）");
    }

    private static String[] splitStatements(String script) {
        StringBuilder sb = new StringBuilder();
        for (String line : script.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        String[] raw = sb.toString().split(";");
        String[] out = new String[raw.length];
        for (int i = 0; i < raw.length; i++) {
            out[i] = raw[i].trim();
        }
        return out;
    }

    private static int countInt(String sql) throws SQLException {
        try (Connection c = open(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }
}
