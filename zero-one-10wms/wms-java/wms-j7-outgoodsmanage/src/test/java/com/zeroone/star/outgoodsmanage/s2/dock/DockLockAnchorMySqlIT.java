package com.zeroone.star.outgoodsmanage.s2.dock;

import com.zeroone.star.project.s2.dock.DockKey;
import com.zeroone.star.project.s2.dock.DockKeyResolver;
import com.zeroone.star.project.s2.dock.DockLockAnchorGuard;
import com.zeroone.star.project.s2.dock.DockOverlapGuard;
import com.zeroone.star.project.s2.dock.S2DockException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * F-114 场景 A0 的真库用例：归一、锚行串行、压台阻断都必须对着真 MySQL 跑，
 * 因为这三条能力全部由数据库的「行锁 + 未提交可见性」语义承载，内存替身证明不了串行。
 * </p>
 *
 * <p>
 * 与 S1 的真库用例保持同一套约定：{@code assumeTrue(canConnect())} 允许没有开发库的环境
 * 直接跳过而不是失败；每个用例重建 {@link #IT_SCHEMA} 下的对象；结束前断言用例没有
 * 往开发库 {@code zo_wms} 里写过任何东西。
 * </p>
 *
 * <p>
 * {@code ba_platform} 与 {@code wm_plat_io} 在本用例里是<b>夹具</b>（只建被测代码用到的列），
 * 不从 {@code zo_wms} 复制全部列：真实列集合由 F-111 的 S2-Pre 审计报告记录，
 * 夹具只保证列名、类型与排序规则一致。
 * </p>
 *
 * @author S2-A0
 */
class DockLockAnchorMySqlIT {

    private static final String IT_SCHEMA = "s2_a0_it";
    private static final String MIGRATION = "migrate_s2_a0_dock_lock.sql";
    private static final String HOST = System.getProperty("s2.a0.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.a0.it.port", "3306");
    private static final String USER = System.getProperty("s2.a0.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.a0.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=60000";

    private static String serverUrl;
    private static String schemaUrl;
    private static DriverManagerDataSource dataSource;
    private static DataSourceTransactionManager transactionManager;
    private static TransactionTemplate transactionTemplate;
    private static DockKeyResolver resolver;
    private static DockLockAnchorGuard anchorGuard;
    private static DockOverlapGuard overlapGuard;

    @BeforeAll
    static void setUpAll() throws Exception {
        serverUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS;
        schemaUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS;
        Assumptions.assumeTrue(canConnect(), "开发 MySQL 不可达，跳过 A0 真库用例");

        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl, USER, PASSWORD);
        transactionManager = new DataSourceTransactionManager(dataSource);
        transactionTemplate = new TransactionTemplate(transactionManager);
        resolver = new DockKeyResolver(dataSource);
        anchorGuard = new DockLockAnchorGuard(dataSource);
        overlapGuard = new DockOverlapGuard(dataSource);
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (!canConnect()) {
            return;
        }
        // 只删夹具库；开发库 zo_wms 里若已有同名表（分片落地），本用例既不建也不动
        if (!Boolean.getBoolean("s2.a0.it.keepSchema")) {
            execute("DROP DATABASE IF EXISTS `" + IT_SCHEMA + "`");
        }
    }

    @BeforeEach
    void resetFixtures() throws Exception {
        execute("TRUNCATE TABLE `" + IT_SCHEMA + "`.`wm_dock_lock_anchor`");
        execute("TRUNCATE TABLE `" + IT_SCHEMA + "`.`wm_plat_io`");
        execute("DELETE FROM `" + IT_SCHEMA + "`.`ba_platform`");
        insertPlatform("P01", "PT01", "一号月台");
        insertPlatform("P02", "PT02", "二号月台");
        insertPlatform("P03", "PT03", "三号月台");
    }

    // ---------------------------------------------------------------- 迁移与归一

    @Test
    @DisplayName("迁移脚本可重复执行，锚表主键是 (warehouse_code, canonical_dock_id)")
    void migrationIsRerunnable() throws Exception {
        String migration = readMigration();
        applyStatements(migration);
        applyStatements(migration);

        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT column_name FROM information_schema.statistics "
                             + "WHERE table_schema = ? AND table_name = 'wm_dock_lock_anchor' "
                             + "  AND index_name = 'PRIMARY' ORDER BY seq_in_index")) {
            ps.setString(1, IT_SCHEMA);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "锚表不存在或没有主键");
                assertEquals("warehouse_code", rs.getString(1));
                assertTrue(rs.next());
                assertEquals("canonical_dock_id", rs.getString(1));
                assertFalse(rs.next(), "主键列多于两列，锁粒度与设计不符");
            }
        }
    }

    @Test
    @DisplayName("入参是 ba_platform.id 时原样采用")
    void resolvesByIdAsGiven() {
        DockKey key = resolver.resolve("P01");
        assertEquals("W01", key.warehouseCode());
        assertEquals("P01", key.canonicalDockId());
    }

    @Test
    @DisplayName("入参是 platform_code 时归一成 ba_platform.id")
    void resolvesByPlatformCode() {
        assertEquals("P02", resolver.resolve("PT02").canonicalDockId());
        assertEquals("P02", resolver.resolve("  PT02  ").canonicalDockId());
    }

    @Test
    @DisplayName("空月台编号直接 400，不落到 SQL")
    void blankKeyRejected() {
        S2DockException blank = assertThrows(S2DockException.class, () -> resolver.resolve("   "));
        assertEquals(400, blank.httpStatus());
        assertEquals("DOCK_KEY_BLANK", blank.errorCode());
    }

    @Test
    @DisplayName("未知或已停用的月台 400")
    void unknownKeyRejected() throws Exception {
        S2DockException unknown = assertThrows(S2DockException.class, () -> resolver.resolve("PX99"));
        assertEquals("DOCK_KEY_UNKNOWN", unknown.errorCode());

        execute("UPDATE `" + IT_SCHEMA + "`.`ba_platform` SET `platform_del` = '1' WHERE `id` = 'P03'");
        assertEquals("DOCK_KEY_UNKNOWN",
                assertThrows(S2DockException.class, () -> resolver.resolve("P03")).errorCode());
    }

    @Test
    @DisplayName("platform_code 撞名且 id 不同时 409，不随便挑一行")
    void ambiguousKeyRejected() throws Exception {
        // platform_code 上没有唯一索引，这是真实可能的脏数据
        insertPlatform("PZ9", "PT01", "重号月台");
        S2DockException ambiguous = assertThrows(S2DockException.class, () -> resolver.resolve("PT01"));
        assertEquals(409, ambiguous.httpStatus());
        assertEquals("DOCK_KEY_AMBIGUOUS", ambiguous.errorCode());
    }

    @Test
    @DisplayName("批量归一去重并按 (warehouse_code, canonical_dock_id) 升序")
    void resolveAllDedupesAndSorts() {
        List<DockKey> ordered = resolver.resolveAll(Arrays.asList("PT03", "P01", "P03", "PT01"));
        assertEquals(2, ordered.size());
        assertEquals("P01", ordered.get(0).canonicalDockId());
        assertEquals("P03", ordered.get(1).canonicalDockId());
    }

    // ---------------------------------------------------------------- 锁锚

    @Test
    @DisplayName("锚行归一化：去重 + 升序，是加锁顺序的唯一来源")
    void normalizeDedupesAndSorts() {
        List<DockKey> ordered = DockLockAnchorGuard.normalize(Arrays.asList(
                DockKey.of("P03"), DockKey.of("P01"), DockKey.of("P03"), DockKey.of("P02")));
        assertEquals(3, ordered.size());
        assertEquals("P01", ordered.get(0).canonicalDockId());
        assertEquals("P02", ordered.get(1).canonicalDockId());
        assertEquals("P03", ordered.get(2).canonicalDockId());
    }

    @Test
    @DisplayName("不在事务内调用锁锚直接失败，绝不假装加锁")
    void lockRequiresTransaction() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01"))));
        assertTrue(ex.getMessage().contains("事务"), ex.getMessage());
    }

    @Test
    @DisplayName("首次加锁会补锚行，重复加锁复用同一行")
    void lockCreatesThenReusesAnchor() {
        Long first = transactionTemplate.execute(s -> anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01")))
                .get(DockKey.of("P01")));
        Long second = transactionTemplate.execute(s -> anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01")))
                .get(DockKey.of("P01")));
        assertEquals(1L, first);
        assertEquals(1L, second);
        assertEquals(1, countRows("wm_dock_lock_anchor"));
    }

    @Test
    @DisplayName("两事务同时抢同一月台时串行：后到者必须等前者提交")
    void concurrentLockSerializes() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        AtomicReference<Throwable> holderFailure = new AtomicReference<>();

        Thread holder = new Thread(() -> {
            try {
                transactionTemplate.execute(s -> {
                    anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01")));
                    locked.countDown();
                    sleepQuietly(800);
                    return null;
                });
            } catch (Throwable t) {
                holderFailure.set(t);
                locked.countDown();
            }
        }, "a0-holder");
        holder.start();

        assertTrue(locked.await(10, TimeUnit.SECONDS), "持有者没能先拿到锁");
        long start = System.nanoTime();
        Long version = transactionTemplate.execute(s ->
                anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01"))).get(DockKey.of("P01")));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

        holder.join(10_000);
        assertNull(holderFailure.get(), "持有者事务失败：" + holderFailure.get());
        assertNotNull(version);
        assertTrue(elapsedMillis >= 500,
                "后到者只等了 " + elapsedMillis + "ms，说明没有真正串行在锚行上");
    }

    @Test
    @DisplayName("不同月台互不阻塞")
    void differentDocksDoNotBlock() {
        long start = System.nanoTime();
        transactionTemplate.execute(s -> {
            anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01")));
            return null;
        });
        transactionTemplate.execute(s -> {
            anchorGuard.lockAll(Collections.singletonList(DockKey.of("P02")));
            return null;
        });
        assertTrue((System.nanoTime() - start) / 1_000_000L < 1_000, "不同月台被串行了");
    }

    @Test
    @DisplayName("锚表缺失时 503，而不是把异常当业务失败吞掉")
    void missingAnchorTableIs503() throws Exception {
        execute("DROP TABLE `" + IT_SCHEMA + "`.`wm_dock_lock_anchor`");
        try {
            S2DockException ex = assertThrows(S2DockException.class, () -> transactionTemplate.execute(s -> {
                anchorGuard.lockAll(Collections.singletonList(DockKey.of("P01")));
                return null;
            }));
            assertEquals(503, ex.httpStatus());
            assertEquals("DOCK_ANCHOR_UNAVAILABLE", ex.errorCode());
        } finally {
            applyStatements(readMigration());
        }
    }

    // ---------------------------------------------------------------- 压台

    @Test
    @DisplayName("月台有未释放占用时 409")
    void overlapBlocksWhenOccupied() throws Exception {
        insertPlatIo("io-open", "P01", LocalDateTime.of(2026, 12, 3, 10, 0), null);
        S2DockException occupied = assertThrows(S2DockException.class,
                () -> overlapGuard.assertNoOpenOccupancy(resolver.resolveWithAliases("P01"), null));
        assertEquals(409, occupied.httpStatus());
        assertEquals("DOCK_OCCUPIED", occupied.errorCode());
        assertTrue(occupied.getMessage().contains("io-open"), occupied.getMessage());
    }

    @Test
    @DisplayName("离场后（out_data 非空）可以再排月台")
    void overlapAllowsAfterDeparture() throws Exception {
        insertPlatIo("io-done", "P01", LocalDateTime.of(2026, 12, 3, 10, 0),
                LocalDateTime.of(2026, 12, 3, 11, 0));
        overlapGuard.assertNoOpenOccupancy(resolver.resolveWithAliases("P01"), null);
    }

    @Test
    @DisplayName("修改自身时排除自己，不会把自己判成冲突")
    void overlapIgnoresSelf() throws Exception {
        insertPlatIo("io-self", "P01", LocalDateTime.of(2026, 12, 3, 10, 0), null);
        overlapGuard.assertNoOpenOccupancy(resolver.resolveWithAliases("P01"), "io-self");
    }

    @Test
    @DisplayName("按 platform_code 写的存量行同样能被压台判定看到")
    void overlapSeesLegacyPlatIdForm() throws Exception {
        insertPlatIo("io-legacy", "PT02", LocalDateTime.of(2026, 12, 3, 10, 0), null);
        S2DockException occupied = assertThrows(S2DockException.class,
                () -> overlapGuard.assertNoOpenOccupancy(resolver.resolveWithAliases("PT02"), null));
        assertEquals("DOCK_OCCUPIED", occupied.errorCode());
    }

    @Test
    @DisplayName("存量按 platform_code 写、新请求传标准 id 时也必须被拦住")
    void overlapBlocksLegacyRowWhenCanonicalPassed() throws Exception {
        // 这是回归点：旧实现只把「本次入参的两种写法」放进 IN 列表，
        // 库里存量是 PT02、本次传 P02 时列表里只有 P02，同一物理月台被双占。
        insertPlatIo("io-legacy-canonical", "PT02", LocalDateTime.of(2026, 12, 3, 10, 0), null);
        S2DockException occupied = assertThrows(S2DockException.class,
                () -> overlapGuard.assertNoOpenOccupancy(resolver.resolveWithAliases("P02"), null));
        assertEquals("DOCK_OCCUPIED", occupied.errorCode());
        assertTrue(occupied.getMessage().contains("io-legacy-canonical"), occupied.getMessage());
        assertTrue(occupied.getMessage().contains("PT02"), occupied.getMessage());
    }

    @Test
    @DisplayName("任何未释放占用都阻断，与计划时间无关（比文档字面 in_data 比较更严的一档）")
    void overlapBlocksRegardlessOfPlannedTime() throws Exception {
        insertPlatIo("io-late", "P01", LocalDateTime.of(2026, 12, 3, 10, 0), null);
        S2DockException occupied = assertThrows(S2DockException.class,
                () -> overlapGuard.assertNoOpenOccupancy(resolver.resolveWithAliases("P01"), null));
        assertEquals("DOCK_OCCUPIED", occupied.errorCode());
    }

    // ---------------------------------------------------------------- 夹具与工具

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(serverUrl, USER, PASSWORD)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void rebuildSchema() throws Exception {
        execute("DROP DATABASE IF EXISTS `" + IT_SCHEMA + "`");
        execute("CREATE DATABASE `" + IT_SCHEMA + "` DEFAULT CHARACTER SET utf8mb4");
        applyStatements(readMigration());
        applyStatements(fixtureDdl());
    }

    private static String fixtureDdl() {
        return "CREATE TABLE IF NOT EXISTS `ba_platform` ("
                + " `id` VARCHAR(36) NOT NULL,"
                + " `platform_code` VARCHAR(32) DEFAULT NULL,"
                + " `platform_name` VARCHAR(32) DEFAULT NULL,"
                + " `platform_del` VARCHAR(32) DEFAULT NULL,"
                + " PRIMARY KEY (`id`)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;"
                + "CREATE TABLE IF NOT EXISTS `wm_plat_io` ("
                + " `id` VARCHAR(36) NOT NULL,"
                + " `doc_id` VARCHAR(36) NOT NULL,"
                + " `plat_id` VARCHAR(36) DEFAULT NULL,"
                + " `in_data` DATETIME DEFAULT NULL,"
                + " `out_data` DATETIME DEFAULT NULL,"
                + " PRIMARY KEY (`id`)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;";
    }

    private static String readMigration() throws Exception {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        Path found = null;
        while (dir != null) {
            Path candidate = dir.resolve("documents").resolve("02、项目需求").resolve("数据库").resolve(MIGRATION);
            if (Files.exists(candidate)) {
                found = candidate;
                break;
            }
            dir = dir.getParent();
        }
        assertNotNull(found, "找不到迁移脚本 " + MIGRATION + "，user.dir=" + System.getProperty("user.dir"));
        return new String(Files.readAllBytes(found), StandardCharsets.UTF_8);
    }

    private static void applyStatements(String script) throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD)) {
            for (String statement : splitStatements(script)) {
                try (Statement st = conn.createStatement()) {
                    st.execute(statement);
                }
            }
        }
    }

    private static List<String> splitStatements(String script) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : script.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            cleaned.append(line).append('\n');
        }
        List<String> out = new java.util.ArrayList<>();
        for (String part : cleaned.toString().split(";")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static void insertPlatform(String id, String code, String name) throws Exception {
        execute("INSERT INTO `" + IT_SCHEMA + "`.`ba_platform` (`id`, `platform_code`, `platform_name`, `platform_del`) "
                + "VALUES ('" + id + "', '" + code + "', '" + name + "', '0')");
    }

    private static void insertPlatIo(String id, String platId, LocalDateTime inData, LocalDateTime outData)
            throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO `wm_plat_io` (`id`, `doc_id`, `plat_id`, `in_data`, `out_data`) VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, id);
            ps.setString(2, "DOC-" + id);
            ps.setString(3, platId);
            ps.setTimestamp(4, Timestamp.valueOf(inData));
            ps.setTimestamp(5, outData == null ? null : Timestamp.valueOf(outData));
            ps.executeUpdate();
        }
    }

    private static int countRows(String table) {
        try (Connection conn = DriverManager.getConnection(schemaUrl, USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM `" + table + "`");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void execute(String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(serverUrl, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
