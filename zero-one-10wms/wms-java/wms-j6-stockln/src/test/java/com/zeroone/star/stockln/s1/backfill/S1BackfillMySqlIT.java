package com.zeroone.star.stockln.s1.backfill;

import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.ledger.S1LedgerMapper;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：S1 期初回填 · 真实 MySQL 集成验证
 * </p>
 *
 * <p>与 {@code S1BackfillServiceTest}（Mockito 单测）的分工：单测证明「编排逻辑对」，
 * 本类证明「在真库上口径也对」——五路取数 SQL 真能跑通、{@code DECIMAL(14,3)} 真按三位小数落库、
 * {@code uk_ledger_biz_idem} 真能挡住重跑重复记账、业务视图 {@code wv_stock} 真能当成对照物。</p>
 *
 * <p>三条纪律：</p>
 * <ul>
 *     <li>只在独立 schema {@code s1_backfill_it} 里建表，跑完销毁；<b>绝不写入 {@code zo_wms}</b>；</li>
 *     <li>类名以 {@code IT} 结尾，surefire 默认包含规则不会选中它，例行 {@code mvn test} 不依赖数据库；</li>
 *     <li>连不上库时整类跳过（{@code assumeTrue}），不伪造结果。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("M2 期初回填 · 真实 MySQL 集成验证")
class S1BackfillMySqlIT {

    private static final String IT_SCHEMA = "s1_backfill_it";
    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s1.it.port", "3306");
    private static final String USER = System.getProperty("s1.it.user", "root");
    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private static final String WAREHOUSE = "IT-WH";
    private static final String CUS = "IT-CUS";
    private static final String GOODS = "IT-GOODS";
    private static final String BATCH = "IT-BATCH";
    private static final String PRO = "2026-12-01";
    private static final String LOCATION = "IT-LOC-01";
    private static final String PALLET = "IT-PALLET-01";
    private static final String UNIT = "KG";

    private static AnnotationConfigApplicationContext context;
    private static S1BackfillService backfillService;
    private static S1LedgerProperties properties;
    private static JdbcTemplate jdbc;
    private static List<String> zoWmsTablesBefore;

    /**
     * 装配回填服务。
     *
     * <p>这里不用 {@code ReflectionTestUtils.setField}：它会把被注入的值拼进 debug 日志，
     * 于是对 CGLIB 代理调用 {@code toString()}，触发 cglib 生成 FastClass —— 那条路要
     * {@code --add-opens java.base/java.lang}，JDK 17 默认不给，集成验证就会在装配阶段挂掉。
     * 这里只做纯反射赋值，全程不碰代理的 {@code toString()}。</p>
     */
    private static void inject(Object target, String fieldName, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("装配 " + target.getClass().getSimpleName()
                    + "." + fieldName + " 失败", ex);
        }
    }

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsTablesBefore = snapshotZoWmsLedgerTables();
        rebuildSchema();

        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");

        context = new AnnotationConfigApplicationContext();
        context.registerBean("itDataSource", DataSource.class, () -> dataSource);
        context.register(ItConfig.class);
        context.refresh();

        backfillService = new S1BackfillService();
        S1ActorResolver actorResolver = Mockito.mock(S1ActorResolver.class);
        Mockito.when(actorResolver.currentUserKey()).thenReturn("it-runner");
        inject(backfillService, "mapper", context.getBean(S1BackfillMapper.class));
        inject(backfillService, "ledgerService", context.getBean(S1LedgerService.class));
        inject(backfillService, "properties", context.getBean(S1LedgerProperties.class));
        inject(backfillService, "actorResolver", actorResolver);
        properties = context.getBean(S1LedgerProperties.class);
        jdbc = new JdbcTemplate(dataSource);

        System.out.println("[IT] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，开发库 zo_wms 中 s1_stock* 表数=" + zoWmsTablesBefore.size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (jdbc != null) {
            System.out.println("[IT] 销毁前行数：余额=" + countOf("s1_stock_lot_balance")
                    + "，流水=" + countOf("s1_stock_reservation_ledger")
                    + "，zo_wms 中 s1_stock* 表数=" + snapshotZoWmsLedgerTables().size());
        }
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
        } else {
            dropSchema();
        }
        assertEquals(zoWmsTablesBefore, snapshotZoWmsLedgerTables(),
                "集成测试不应在 zo_wms 里创建任何 s1_stock* 表");
    }

    @BeforeEach
    void cleanTables() {
        jdbc.execute("TRUNCATE TABLE s1_stock_reservation_ledger");
        jdbc.execute("TRUNCATE TABLE s1_stock_lot_balance");
        jdbc.execute("TRUNCATE TABLE wm_to_up_goods");
        jdbc.execute("TRUNCATE TABLE wm_to_down_goods");
        jdbc.execute("TRUNCATE TABLE wm_om_qm_i");
        jdbc.execute("TRUNCATE TABLE wm_in_qm_i");
        jdbc.execute("TRUNCATE TABLE wm_his_stock_data");
        jdbc.execute("TRUNCATE TABLE wm_notice_conf");
        jdbc.execute("TRUNCATE TABLE md_bin");
        properties.setEnabled(true);
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("历史存量回填：账本余额 = 业务真账净额，流水留下 PUTAWAY 痕迹")
    void backfillPostsOnHandSnapshot() {
        seedBin(LOCATION, "IT-BIN-01");
        seedHistory("120");

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(1, report.getPostedItems(), "历史存量应记 1 笔");
        assertEquals("120.000", onHandQty("physical_qty"));
        assertEquals(1, ledgerCount("BACKFILL:ON_HAND:"));
        assertEquals("PUTAWAY", ledgerText(
                "BACKFILL:ON_HAND:" + LOCATION + "|" + PALLET + "|" + CUS + "|" + GOODS + "||" + PRO, "op_type"));
    }

    @Test
    @DisplayName("重跑同一份快照：判重放，不二次加量")
    void replayDoesNotDoublePost() {
        seedBin(LOCATION, "IT-BIN-01");
        seedHistory("120");

        backfillService.apply(WAREHOUSE);
        S1BackfillReport again = backfillService.apply(WAREHOUSE);

        assertEquals(1, again.getReplayedItems(), "第二次应全部判重放");
        assertEquals(0, again.getPostedItems());
        assertEquals("120.000", onHandQty("physical_qty"), "重放不得再次加量");
        assertEquals(1, ledgerCount("BACKFILL:ON_HAND:"));
    }

    @Test
    @DisplayName("已分配占用：记进同一行的占用列，实物量不被扣")
    void allocatedSegmentPostsOccupancy() {
        seedBin(LOCATION, "IT-BIN-01");
        seedUp("120", BATCH);
        seedOm("10", BATCH, "N");

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(2, report.getPostedItems(), "实物 + 占用各记 1 笔");
        assertEquals("120.000", onHandQty("physical_qty"), "占用不扣实物");
        assertEquals("10.000", onHandQty("allocated_outbound_qty"));
        assertEquals(1, ledgerCount("BACKFILL:ALLOCATED:"));
    }

    @Test
    @DisplayName("在途段：已下架未回单的货进 IN_TRANSIT 桶")
    void inTransitSegmentPostsIntoInTransitBucket() {
        seedBin(LOCATION, "IT-BIN-01");
        seedUp("30", BATCH);
        seedDown("30", BATCH, "OM-IT-001");

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(1, report.getInTransitRows());
        assertEquals("30.000", inTransitQty("physical_qty"));
        assertEquals(1, ledgerCount("BACKFILL:IN_TRANSIT:"));
    }

    @Test
    @DisplayName("已回单的行不再算在途")
    void returnedInTransitIsExcluded() {
        seedBin(LOCATION, "IT-BIN-01");
        seedUp("30", BATCH);
        seedDown("30", BATCH, "OM-IT-002");
        jdbc.update("INSERT INTO wm_notice_conf (id, wm_notice_id, cus_code) VALUES (?, ?, ?)",
                "NC-1", "OM-IT-002", CUS);

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(0, report.getInTransitRows(), "已回单不算在途");
        assertEquals(0, ledgerCount("BACKFILL:IN_TRANSIT:"));
        assertEquals(0, countOf("s1_stock_lot_balance"));
    }

    @Test
    @DisplayName("视图被重复储位放大时，差异清单必须报出来")
    void viewMismatchIsReported() {
        seedBin(LOCATION, "IT-BIN-01");
        seedBin(LOCATION, "IT-BIN-02");
        seedHistory("120");

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_VIEW_MISMATCH.equals(diff.getReason())) {
                found = true;
                assertEquals(0, new BigDecimal("240").compareTo(diff.getExpectedQty()),
                        "视图把数量放大了一倍");
                assertEquals(0, new BigDecimal("120").compareTo(diff.getActualQty()),
                        "回填按去重储位取数，不放大");
            }
        }
        assertTrue(found, "视图净额对不上必须登记差异");
    }

    @Test
    @DisplayName("缺计量单位的行不记账，并说清缺哪个字段")
    void missingUnitIsSkipped() {
        seedBin(LOCATION, "IT-BIN-01");
        jdbc.update("INSERT INTO wm_his_stock_data (id, cus_code, ku_wei_bian_ma, bin_id, goods_id, count, base_unit,"
                        + " pro_data) VALUES (?, ?, ?, ?, ?, ?, NULL, ?)",
                "HIS-1", CUS, LOCATION, PALLET, GOODS, "120", PRO);

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(1, report.getSkippedItems());
        assertEquals(0, report.getPostedItems());
        assertEquals(0, countOf("s1_stock_lot_balance"), "跳过就不得留下余额行");
        assertTrue(report.getItems().get(0).getReason().contains("base_unit"));
    }

    @Test
    @DisplayName("净额非正的行不记账")
    void nonPositiveNetIsSkipped() {
        seedBin(LOCATION, "IT-BIN-01");
        seedUp("30", BATCH);
        seedDown("50", BATCH, "OM-IT-003");

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(1, report.getSkippedItems());
        assertTrue(report.getItems().get(0).getReason().contains("非正"));
    }

    @Test
    @DisplayName("已冻结的余额行不再写账，冻结状态原样保留")
    void frozenRowIsNotWritten() {
        seedBin(LOCATION, "IT-BIN-01");
        seedHistory("120");
        backfillService.apply(WAREHOUSE);
        jdbc.update("UPDATE s1_stock_lot_balance SET reconcile_status = 'DRIFT_FROZEN'");

        S1BackfillReport again = backfillService.apply(WAREHOUSE);

        assertEquals(1, again.getSkippedItems());
        assertEquals(0, again.getPostedItems());
        assertEquals("120.000", onHandQty("physical_qty"), "冻结行不得被再次写入");
        assertEquals("DRIFT_FROZEN", reconcileStatus());
    }

    @Test
    @DisplayName("账本没开时回填阻断，一行都不写")
    void ledgerDisabledBlocksBackfill() {
        seedBin(LOCATION, "IT-BIN-01");
        seedHistory("120");
        properties.setEnabled(false);

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        assertEquals(S1BackfillReport.STATUS_BLOCKED, report.getStatus());
        assertEquals(0, countOf("s1_stock_lot_balance"));
        assertEquals(0, countOf("s1_stock_reservation_ledger"));
    }

    @Test
    @DisplayName("没有批次归属的行必须进差异清单")
    void noBatchRowsAreReported() {
        seedBin(LOCATION, "IT-BIN-01");
        seedHistory("120");

        S1BackfillReport report = backfillService.apply(WAREHOUSE);

        boolean found = false;
        for (S1BackfillReport.Diff diff : report.getDiffs()) {
            if (S1BackfillReport.Diff.REASON_NO_BATCH.equals(diff.getReason())) {
                found = true;
            }
        }
        assertTrue(found, "历史存量没有批次，必须显式登记");
        assertEquals(S1BackfillReport.STATUS_REVIEW_REQUIRED, report.getStatus());
    }

    // ---------------------------------------------------------------- 数据准备

    private static void seedBin(String kuWei, String id) {
        jdbc.update("INSERT INTO md_bin (id, ku_wei_bian_ma) VALUES (?, ?)", id, kuWei);
    }

    private static void seedHistory(String qty) {
        jdbc.update("INSERT INTO wm_his_stock_data (id, cus_code, ku_wei_bian_ma, bin_id, goods_id, count,"
                        + " base_unit, pro_data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                "HIS-" + qty, CUS, LOCATION, PALLET, GOODS, qty, UNIT, PRO);
    }

    private static void seedUp(String qty, String batch) {
        jdbc.update("INSERT INTO wm_to_up_goods (id, create_date, goods_id, goods_qua, goods_unit, goods_batch,"
                        + " goods_pro_data, ku_wei_bian_ma, bin_id, cus_code, base_unit, base_goodscount)"
                        + " VALUES (?, NOW(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "UP-" + qty, GOODS, qty, UNIT, batch, PRO, LOCATION, PALLET, CUS, UNIT, qty);
    }

    private static void seedDown(String qty, String batch, String orderId) {
        jdbc.update("INSERT INTO wm_to_down_goods (id, create_date, order_id, goods_id, goods_qua, goods_quaok,"
                        + " goods_unit, goods_batch, goods_pro_data, ku_wei_bian_ma, bin_id_from, bin_id_to,"
                        + " cus_code, base_unit, base_goodscount) VALUES (?, NOW(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "DOWN-" + orderId, orderId, GOODS, qty, qty, UNIT, batch, PRO, LOCATION, PALLET, "IT-BIN-01",
                CUS, UNIT, qty);
    }

    private static void seedOm(String qty, String batch, String binSta) {
        jdbc.update("INSERT INTO wm_om_qm_i (id, om_notice_id, goods_id, om_quat, qm_ok_quat, pro_data, tin_id,"
                        + " goods_unit, goods_batch, bin_id, bin_sta, cus_code, base_unit, base_goodscount)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "OM-" + binSta, "OM-IT-010", GOODS, qty, qty, PRO, PALLET, UNIT, batch, LOCATION, binSta, CUS,
                UNIT, qty);
    }

    // ---------------------------------------------------------------- 断言辅助

    private static String onHandQty(String column) {
        List<String> values = jdbc.queryForList("SELECT " + column + " FROM s1_stock_lot_balance"
                + " WHERE storage_bucket = ? AND location_code = ? AND goods_id = ?",
                String.class, S1LedgerPosting.BUCKET_ON_HAND, LOCATION, GOODS);
        return values.isEmpty() ? null : values.get(0);
    }

    private static String inTransitQty(String column) {
        List<String> values = jdbc.queryForList("SELECT " + column + " FROM s1_stock_lot_balance"
                + " WHERE storage_bucket = ? AND location_code = ? AND goods_id = ?",
                String.class, S1LedgerPosting.BUCKET_IN_TRANSIT, LOCATION, GOODS);
        return values.isEmpty() ? null : values.get(0);
    }

    private static String reconcileStatus() {
        List<String> values = jdbc.queryForList(
                "SELECT reconcile_status FROM s1_stock_lot_balance WHERE storage_bucket = ?",
                String.class, S1LedgerPosting.BUCKET_ON_HAND);
        return values.isEmpty() ? null : values.get(0);
    }

    private static int ledgerCount(String prefix) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM s1_stock_reservation_ledger WHERE biz_idem_key LIKE ?",
                Integer.class, prefix + "%");
        return count == null ? 0 : count;
    }

    private static String ledgerText(String bizIdemKey, String column) {
        List<String> values = jdbc.queryForList(
                "SELECT " + column + " FROM s1_stock_reservation_ledger WHERE biz_idem_key = ?",
                String.class, bizIdemKey);
        return values.isEmpty() ? null : values.get(0);
    }

    private static int countOf(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- 建库与 DDL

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
            for (String fileName : new String[]{
                    "migrate_s1_stock_lot_balance.sql",
                    "migrate_s1_stock_reservation_ledger.sql"}) {
                for (String sql : loadMigration(fileName)) {
                    try {
                        st.execute(sql);
                    } catch (Exception ex) {
                        throw new IllegalStateException("执行 " + fileName + " 失败：" + sql, ex);
                    }
                }
            }
            createSourceTables(st);
            createBusinessView(st);
            List<String> created = tablesOf(conn, IT_SCHEMA);
            if (!created.contains("s1_stock_lot_balance")
                    || !created.contains("s1_stock_reservation_ledger")) {
                throw new IllegalStateException("建表后 " + IT_SCHEMA + " 里没有预期的两张表：" + created);
            }
            System.out.println("[IT] 已按仓库迁移脚本在 " + IT_SCHEMA + " 建好两张表：" + created);
        }
        List<String> zoWmsAfterDdl = snapshotZoWmsLedgerTables();
        if (!zoWmsAfterDdl.equals(zoWmsTablesBefore)) {
            dropSchema();
            throw new IllegalStateException("建表期间 zo_wms 的 s1_stock* 表发生了变化（"
                    + zoWmsTablesBefore + " → " + zoWmsAfterDdl + "），已销毁临时 schema 并中止");
        }
    }

    /** 在临时 schema 里造出取数要用的源表（列取业务真表用到的那几列，够用即可）。 */
    private static void createSourceTables(Statement st) throws Exception {
        st.execute("CREATE TABLE md_bin (id VARCHAR(64) NOT NULL PRIMARY KEY, ku_wei_bian_ma VARCHAR(64))");
        st.execute("CREATE TABLE wm_his_stock_data (id VARCHAR(64) NOT NULL PRIMARY KEY, cus_code VARCHAR(32),"
                + " ku_wei_bian_ma VARCHAR(64), bin_id VARCHAR(64), goods_id VARCHAR(64),"
                + " count DECIMAL(14,3), base_unit VARCHAR(32), pro_data VARCHAR(32))");
        st.execute("CREATE TABLE wm_to_up_goods (id VARCHAR(64) NOT NULL PRIMARY KEY, create_date DATETIME,"
                + " goods_id VARCHAR(64), goods_qua DECIMAL(14,3), goods_unit VARCHAR(32), order_id VARCHAR(64),"
                + " goods_batch VARCHAR(64), goods_pro_data VARCHAR(32), ku_wei_bian_ma VARCHAR(64),"
                + " bin_id VARCHAR(64), cus_code VARCHAR(32), base_unit VARCHAR(32), base_goodscount DECIMAL(14,3))");
        st.execute("CREATE TABLE wm_to_down_goods (id VARCHAR(64) NOT NULL PRIMARY KEY, create_date DATETIME,"
                + " order_id VARCHAR(64), goods_id VARCHAR(64), goods_qua DECIMAL(14,3), goods_quaok DECIMAL(14,3),"
                + " goods_unit VARCHAR(32), goods_batch VARCHAR(64), goods_pro_data VARCHAR(32),"
                + " ku_wei_bian_ma VARCHAR(64), bin_id_from VARCHAR(64), bin_id_to VARCHAR(64),"
                + " cus_code VARCHAR(32), base_unit VARCHAR(32), base_goodscount DECIMAL(14,3))");
        st.execute("CREATE TABLE wm_om_qm_i (id VARCHAR(64) NOT NULL PRIMARY KEY, om_notice_id VARCHAR(64),"
                + " goods_id VARCHAR(64), om_quat DECIMAL(14,3), qm_ok_quat DECIMAL(14,3), pro_data VARCHAR(32),"
                + " tin_id VARCHAR(64), goods_unit VARCHAR(32), goods_batch VARCHAR(64), bin_id VARCHAR(64),"
                + " bin_sta VARCHAR(8), cus_code VARCHAR(32), base_unit VARCHAR(32), base_goodscount DECIMAL(14,3))");
        st.execute("CREATE TABLE wm_in_qm_i (id VARCHAR(64) NOT NULL PRIMARY KEY, im_notice_id VARCHAR(64),"
                + " goods_id VARCHAR(64), goods_qua DECIMAL(14,3), goods_unit VARCHAR(32), goods_batch VARCHAR(64),"
                + " pro_data VARCHAR(32), tin_id VARCHAR(64), bin_id VARCHAR(64), bin_sta VARCHAR(8),"
                + " cus_code VARCHAR(32), base_unit VARCHAR(32), base_goodscount DECIMAL(14,3))");
        st.execute("CREATE TABLE wm_notice_conf (id VARCHAR(64) NOT NULL PRIMARY KEY, wm_notice_id VARCHAR(64),"
                + " cus_code VARCHAR(32), beizhu VARCHAR(255))");
    }

    /**
     * 在临时 schema 里造一份业务视图 {@code wv_stock}：按生产视图的分组与过滤口径，
     * 但刻意保留「直接 join md_bin」的行为 —— 这样才能验证回填用去重储位取数时，
     * 视图被放大导致的差异会被登记出来，而不是悄悄跟着放大。
     */
    private static void createBusinessView(Statement st) throws Exception {
        st.execute("CREATE VIEW wv_stock AS SELECT ku_wei_bian_ma, bin_id, cus_code, goods_id,"
                + " goods_pro_data, base_unit, CAST(SUM(qty) AS SIGNED) AS base_goodscount FROM ("
                + " SELECT up.ku_wei_bian_ma AS ku_wei_bian_ma, TRIM(up.bin_id) AS bin_id, up.cus_code AS cus_code,"
                + " up.goods_id AS goods_id, IFNULL(up.goods_pro_data,'') AS goods_pro_data,"
                + " IFNULL(up.base_unit, up.goods_unit) AS base_unit, up.base_goodscount AS qty"
                + " FROM wm_to_up_goods up JOIN md_bin mb ON mb.ku_wei_bian_ma = up.ku_wei_bian_ma"
                + " WHERE TO_DAYS(up.create_date) = TO_DAYS(NOW())"
                + " UNION ALL"
                + " SELECT dn.ku_wei_bian_ma, TRIM(dn.bin_id_from), dn.cus_code, dn.goods_id,"
                + " IFNULL(dn.goods_pro_data,''), IFNULL(dn.base_unit, dn.goods_unit), 0 - dn.base_goodscount"
                + " FROM wm_to_down_goods dn JOIN md_bin mb ON mb.ku_wei_bian_ma = dn.ku_wei_bian_ma"
                + " WHERE TO_DAYS(dn.create_date) = TO_DAYS(NOW())"
                + " UNION ALL"
                + " SELECT hs.ku_wei_bian_ma, TRIM(hs.bin_id), hs.cus_code, hs.goods_id, IFNULL(hs.pro_data,''),"
                + " hs.base_unit, hs.count FROM wm_his_stock_data hs"
                + " JOIN md_bin mb ON mb.ku_wei_bian_ma = hs.ku_wei_bian_ma"
                + " UNION ALL"
                + " SELECT om.bin_id, TRIM(om.tin_id), om.cus_code, om.goods_id, IFNULL(om.pro_data,''),"
                + " IFNULL(om.base_unit, om.goods_unit), 0 - om.base_goodscount FROM wm_om_qm_i om"
                + " JOIN md_bin mb ON mb.ku_wei_bian_ma = om.bin_id WHERE om.bin_sta IN ('N','I')"
                + " UNION ALL"
                + " SELECT iq.bin_id, TRIM(iq.tin_id), iq.cus_code, iq.goods_id, IFNULL(iq.pro_data,''),"
                + " IFNULL(iq.base_unit, iq.goods_unit), iq.base_goodscount FROM wm_in_qm_i iq"
                + " JOIN md_bin mb ON mb.ku_wei_bian_ma = iq.bin_id"
                + " WHERE iq.bin_sta IN ('N','I') AND iq.bin_id IS NOT NULL AND iq.bin_id <> ' '"
                + " ) t GROUP BY ku_wei_bian_ma, bin_id, cus_code, goods_id, goods_pro_data, base_unit"
                + " HAVING SUM(qty) <> 0");
    }

    private static List<String> tablesOf(Connection conn, String schema) throws Exception {
        List<String> tables = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES "
                     + "WHERE TABLE_SCHEMA = '" + schema + "'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        return tables;
    }

    /** 读仓库里的真实迁移脚本（唯一事实源），只把 USE 目标换成临时 schema。 */
    private static List<String> loadMigration(String fileName) throws IOException {
        Path dir = findDbDir();
        Path file = dir.resolve(fileName);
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
            throw new IllegalStateException(fileName + " 仍指向 zo_wms，拒绝执行（防止污染开发库）");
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

    /** 开发库里 s1_stock* 表的清单，用来证明集成测试没碰它。 */
    private static List<String> snapshotZoWmsLedgerTables() {
        List<String> tables = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES "
                     + "WHERE TABLE_SCHEMA = 'zo_wms' AND TABLE_NAME LIKE 's1\\_stock%' ORDER BY TABLE_NAME")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        } catch (Exception ex) {
            System.out.println("[IT] 读取 zo_wms 表清单失败：" + ex.getMessage());
        }
        return tables;
    }

    // ---------------------------------------------------------------- Spring 装配

    /**
     * 最小化装配：不启 Spring Boot，只装数据源 + MyBatis + 事务代理，
     * 让 {@code S1LedgerService#post} 的 {@code @Transactional} 真的经过 Spring 代理。
     */
    @Configuration
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = {S1LedgerMapper.class, S1BackfillMapper.class},
            sqlSessionFactoryRef = "itSqlSessionFactory")
    static class ItConfig {

        @Bean
        public SqlSessionFactory itSqlSessionFactory(DataSource itDataSource) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(itDataSource);
            return factory.getObject();
        }

        @Bean
        public PlatformTransactionManager transactionManager(DataSource itDataSource) {
            return new DataSourceTransactionManager(itDataSource);
        }

        @Bean
        public S1LedgerProperties s1LedgerProperties() {
            S1LedgerProperties ledgerProperties = new S1LedgerProperties();
            ledgerProperties.setEnabled(true);
            ledgerProperties.setMaxOptimisticRetries(3);
            ledgerProperties.setDefaultOperator("it-runner");
            ledgerProperties.setWarehouse(WAREHOUSE);
            return ledgerProperties;
        }

        @Bean
        public S1LedgerService s1LedgerService(S1LedgerMapper mapper, S1LedgerProperties ledgerProperties) {
            return new S1LedgerService(mapper, ledgerProperties);
        }

        /**
         * 集成验证里没有登录上下文，用固定身份代替（与真实运行时的当前登录账号等价）。
         *
         * <p>刻意不注册成 Bean：Mockito 的 mock 被 Spring 当成 Bean 处理时，会按 {@code @Resource}
         * 去填它继承来的 {@code userHolder} 字段 —— 那是真实运行时的登录上下文依赖，集成验证里没有，
         * 注册必然装配失败。因此这里只交出账本内核的 Bean，回填服务由测试自己装配。</p>
         */
    }
}
