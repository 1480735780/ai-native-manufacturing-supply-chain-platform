package com.zeroone.star.stockln.s1.reconcile;

import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerMapper;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.apache.ibatis.session.SqlSessionFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：S1 小时级三方对账 · 真实 MySQL 集成验证
 * </p>
 *
 * <p>
 * 验证三件在单元测试里证明不了的事：
 * </p>
 * <ul>
 *     <li>对账 SQL 在真 MySQL 上真能跑出账本侧与业务侧的数字；</li>
 *     <li>冻结是真的把 {@code s1_stock_lot_balance.reconcile_status} 改成 DRIFT_FROZEN，
 *         并且账本内核随即拒绝往这批余额行里写；</li>
 *     <li>解冻滞回是真的按 DRIFT_FROZEN → UNFREEZE_PENDING → UNFREEZE_VERIFYING → OK
 *         一步步落库，而不是只在内存里换个说法。</li>
 * </ul>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("M2 小时级三方对账 · 真实 MySQL 集成验证")
class S1ReconcileMySqlIT {

    private static final String IT_SCHEMA = "s1_reconcile_it";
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
    private static final String PRO = "2026-12-01";
    private static final String LOCATION = "IT-LOC-01";
    private static final String PALLET = "IT-PALLET-01";
    private static final String UNIT = "KG";

    private static AnnotationConfigApplicationContext context;
    private static S1ReconcileService reconcileService;
    private static S1LedgerService ledgerService;
    private static JdbcTemplate jdbc;
    private static List<String> zoWmsTablesBefore;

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

        reconcileService = new S1ReconcileService();
        inject(reconcileService, "reconcileMapper", context.getBean(S1ReconcileMapper.class));
        inject(reconcileService, "reconcileProperties", context.getBean(S1ReconcileProperties.class));
        ledgerService = context.getBean(S1LedgerService.class);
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
        jdbc.execute("TRUNCATE TABLE md_goods");
        jdbc.execute("TRUNCATE TABLE md_bin");
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("账本净可用量与业务真账一致：报正常，余额行不动")
    void matchedLedgerAndBusinessReportOk() {
        seedBin();
        seedHistory("120", "120");
        seedLedgerRow("ON_HAND", "120.000", "0.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
        assertEquals(0, report.getDriftCount());
        assertEquals("OK", reconcileStatus());
        assertEquals("120.000", ledgerQty("physical_qty"));
    }

    @Test
    @DisplayName("账本比业务真账多 20：冻结该仓，余额行状态改成 DRIFT_FROZEN，且数量不变")
    void onHandDriftFreezesWarehouse() {
        seedBin();
        seedHistory("100", "100");
        seedLedgerRow("ON_HAND", "120.000", "0.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        assertEquals(1, report.getDriftCount());
        assertEquals("DRIFT_FROZEN", reconcileStatus());
        assertEquals("120.000", ledgerQty("physical_qty"), "对账不得改写账本数量");
    }

    @Test
    @DisplayName("账本有占用 20：净可用量 100 与业务 100 对得上，不算漂移")
    void allocatedIsSubtractedFromLedgerSide() {
        seedBin();
        seedHistory("100", "100");
        seedLedgerRow("ON_HAND", "120.000", "20.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(0, report.getDriftCount());
        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
        assertEquals("OK", reconcileStatus());
    }

    @Test
    @DisplayName("业务侧有 20 待上架：业务真账要扣掉待上架，否则两边永远差一份")
    void pendingIsExcludedFromBusinessSide() {
        seedBin();
        seedHistory("100", "100");
        seedPending("20", "20");
        seedLedgerRow("ON_HAND", "100.000", "0.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(0, report.getDriftCount(), "待上架不应算成漂移");
        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
    }

    @Test
    @DisplayName("在途量对不上：冻结该仓，并在报告里单独列在途差异")
    void inTransitDriftFreezesWarehouse() {
        seedBin();
        seedDown("40", "OM-IT-001");
        seedLedgerRow("IN_TRANSIT", "25.000", "0.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(1, report.getInTransitDriftCount());
        assertEquals(S1ReconcileDiff.REASON_IN_TRANSIT_DRIFT, report.getInTransitDiffs().get(0).getReason());
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        assertEquals("DRIFT_FROZEN", reconcileStatus());
    }

    @Test
    @DisplayName("已回单的在途行不算业务在途：业务侧是 0，账本还挂着 40 就是漂移")
    void returnedInTransitIsExcluded() {
        seedBin();
        seedDown("40", "OM-IT-001");
        seedNoticeConf("OM-IT-001");
        seedLedgerRow("IN_TRANSIT", "40.000", "0.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        // 回单后业务侧不再算在途，所以账本这 40 全部落在漂移里（若排除失效，业务侧会是 40，反而查不出问题）
        assertEquals(1, report.getInTransitDriftCount());
        assertEquals(0, new BigDecimal("40").compareTo(report.getInTransitDiffs().get(0).getDiffQty()));
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
    }

    @Test
    @DisplayName("单位换算不一致：出人工修复单但不冻结整仓（会签 A9，2026-12-02）")
    void unitMismatchProducesRepairOrderWithoutFreezing() {
        seedBin();
        seedGoodsChlShl("1");
        seedHistory("100", "2");
        seedLedgerRow("ON_HAND", "100.000", "0.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(1, report.getRepairOrderCount());
        assertEquals(S1ReconcileDiff.REASON_UNIT_MISMATCH, report.getRepairOrders().get(0).getReason());
        assertEquals(S1ReconcileReport.STATUS_OK, report.getStatus());
        assertTrue(report.getSummary().contains("不冻结整仓"));
    }

    @Test
    @DisplayName("冻结之后账本内核拒绝往这批余额行写入（唯一例外是人工对冲流水）")
    void frozenRowBlocksLedgerPosting() {
        seedBin();
        seedHistory("100", "100");
        seedLedgerRow("ON_HAND", "120.000", "0.000");
        reconcileService.run(WAREHOUSE, false);

        S1LedgerViolationException error = assertThrows(S1LedgerViolationException.class,
                () -> ledgerService.post(publishCommand("10")));
        assertTrue(error.getMessage().contains("冻结"), "拒绝原因里必须写明是冻结：" + error.getMessage());
    }

    @Test
    @DisplayName("解冻要走人工确认 + 连续两次对账正常：状态一档一档往前推")
    void unfreezeNeedsTwoOkRuns() {
        seedBin();
        seedHistory("100", "100");
        seedLedgerRow("ON_HAND", "120.000", "0.000");
        reconcileService.run(WAREHOUSE, false);
        assertEquals("DRIFT_FROZEN", reconcileStatus());

        // 人工先把差异处理掉（把账本数量改回与业务一致）
        jdbc.update("UPDATE s1_stock_lot_balance SET physical_qty = 100.000 WHERE warehouse_code = ?", WAREHOUSE);

        S1ReconcileReport pending = reconcileService.run(WAREHOUSE, true);
        assertEquals(S1ReconcileReport.STATUS_UNFREEZE_PENDING, pending.getStatus());
        assertEquals("UNFREEZE_PENDING", reconcileStatus());

        S1ReconcileReport verifying = reconcileService.run(WAREHOUSE, false);
        assertEquals(S1ReconcileReport.STATUS_UNFREEZE_VERIFYING, verifying.getStatus(), verifying.getSummary());
        assertEquals("UNFREEZE_VERIFYING", reconcileStatus());

        S1ReconcileReport ok = reconcileService.run(WAREHOUSE, false);
        assertEquals(S1ReconcileReport.STATUS_OK, ok.getStatus(), ok.getSummary());
        assertEquals("OK", reconcileStatus());
    }

    @Test
    @DisplayName("解冻复核期间漂移回来了：重新打回冻结态，不许继续解冻")
    void driftDuringUnfreezeRefreezes() {
        seedBin();
        seedHistory("100", "100");
        seedLedgerRow("ON_HAND", "120.000", "0.000");
        reconcileService.run(WAREHOUSE, false);
        jdbc.update("UPDATE s1_stock_lot_balance SET physical_qty = 100.000 WHERE warehouse_code = ?", WAREHOUSE);
        reconcileService.run(WAREHOUSE, true);
        assertEquals("UNFREEZE_PENDING", reconcileStatus());

        // 差异又回来了
        jdbc.update("UPDATE s1_stock_lot_balance SET physical_qty = 130.000 WHERE warehouse_code = ?", WAREHOUSE);
        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
        assertEquals("DRIFT_FROZEN", reconcileStatus());
    }

    @Test
    @DisplayName("在途桶出现占用：守恒自检命中，冻结该仓")
    void inTransitOccupancyFreezesWarehouse() {
        seedBin();
        seedLedgerRow("IN_TRANSIT", "40.000", "40.000");

        S1ReconcileReport report = reconcileService.run(WAREHOUSE, false);

        assertEquals(1, report.getConservationViolationCount());
        assertEquals(S1ReconcileReport.STATUS_DRIFT_FROZEN, report.getStatus());
    }

    @Test
    @DisplayName("对账只改状态不改数量：全程账本数量列保持原值")
    void reconcileNeverChangesQuantities() {
        seedBin();
        seedHistory("100", "100");
        seedLedgerRow("ON_HAND", "120.000", "0.000");

        reconcileService.run(WAREHOUSE, false);

        assertEquals("120.000", ledgerQty("physical_qty"));
        assertEquals("0.000", ledgerQty("allocated_outbound_qty"));
        assertEquals(0, countOf("s1_stock_reservation_ledger"), "对账不写流水");
    }

    // ---------------------------------------------------------------- 数据准备

    private static S1LedgerCommand publishCommand(String qty) {
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(WAREHOUSE)
                .storageBucket("ON_HAND")
                .locationCode(LOCATION)
                .palletId(PALLET)
                .cusCode(CUS)
                .goodsId(GOODS)
                .goodsBatch("")
                .proData(PRO)
                .build();
        return S1LedgerCommand.builder()
                .op(S1LedgerOp.PUTAWAY)
                .key(key)
                .qty(new BigDecimal(qty))
                .baseUnit(UNIT)
                .bizIdemKey("IT-PUBLISH:" + qty)
                .build();
    }

    private static void seedBin() {
        jdbc.update("INSERT INTO md_bin (id, ku_wei_bian_ma) VALUES (?, ?)", "IT-BIN-01", LOCATION);
    }

    private static void seedGoodsChlShl(String chlShl) {
        jdbc.update("INSERT INTO md_goods (id, shp_bian_ma, chl_shl) VALUES (?, ?, ?)",
                "IT-GOODS-001", GOODS, new BigDecimal(chlShl));
    }

    private static void seedHistory(String qty, String goodsQua) {
        jdbc.update("INSERT INTO wm_his_stock_data (id, cus_code, ku_wei_bian_ma, bin_id, goods_id,"
                        + " count, goods_qua, base_unit, pro_data) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "IT-HIS-001", CUS, LOCATION, "IT-BIN-01", GOODS,
                new BigDecimal(qty), new BigDecimal(goodsQua), UNIT, PRO);
    }

    private static void seedPending(String qty, String goodsQua) {
        jdbc.update("INSERT INTO wm_in_qm_i (id, im_notice_id, goods_id, goods_qua, goods_unit, goods_batch,"
                        + " pro_data, tin_id, bin_id, bin_sta, cus_code, base_unit, base_goodscount)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "IT-IN-001", "IM-IT-001", GOODS, new BigDecimal(goodsQua), UNIT, "",
                PRO, "IT-TIN-01", LOCATION, "N", CUS, UNIT, new BigDecimal(qty));
    }

    private static void seedDown(String qty, String orderId) {
        jdbc.update("INSERT INTO wm_to_down_goods (id, create_date, order_id, goods_id, goods_qua, goods_quaok,"
                        + " goods_unit, goods_batch, goods_pro_data, ku_wei_bian_ma, bin_id_from, bin_id_to,"
                        + " cus_code, base_unit, base_goodscount) VALUES (?, NOW(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "IT-DOWN-001", orderId, GOODS, new BigDecimal(qty), new BigDecimal(qty),
                UNIT, "", PRO, LOCATION, "IT-BIN-01", "IT-BIN-TO", CUS, UNIT, new BigDecimal(qty));
    }

    private static void seedNoticeConf(String wmNoticeId) {
        jdbc.update("INSERT INTO wm_notice_conf (id, wm_notice_id, cus_code) VALUES (?, ?, ?)",
                "IT-NOTICE-001", wmNoticeId, CUS);
    }

    private static void seedLedgerRow(String bucket, String physical, String allocated) {
        jdbc.update("INSERT INTO s1_stock_lot_balance (warehouse_code, storage_bucket, location_code, pallet_id,"
                        + " cus_code, goods_id, goods_batch, pro_data, base_unit, physical_qty,"
                        + " allocated_outbound_qty, reconcile_status, version) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OK', 1)",
                WAREHOUSE, bucket, LOCATION, PALLET, CUS, GOODS, "", PRO, UNIT,
                new BigDecimal(physical), new BigDecimal(allocated));
    }

    private static String reconcileStatus() {
        return jdbc.queryForObject("SELECT reconcile_status FROM s1_stock_lot_balance WHERE warehouse_code = ?",
                String.class, WAREHOUSE);
    }

    private static String ledgerQty(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM s1_stock_lot_balance WHERE warehouse_code = ?",
                String.class, WAREHOUSE);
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

    /** 在临时 schema 里造出对账取数要用的源表。 */
    private static void createSourceTables(Statement st) throws Exception {
        st.execute("CREATE TABLE md_bin (id VARCHAR(64) NOT NULL PRIMARY KEY, ku_wei_bian_ma VARCHAR(64))");
        st.execute("CREATE TABLE md_goods (id VARCHAR(64) NOT NULL PRIMARY KEY, shp_bian_ma VARCHAR(64),"
                + " chl_shl DECIMAL(18,6))");
        st.execute("CREATE TABLE wm_his_stock_data (id VARCHAR(64) NOT NULL PRIMARY KEY, cus_code VARCHAR(32),"
                + " ku_wei_bian_ma VARCHAR(64), bin_id VARCHAR(64), goods_id VARCHAR(64),"
                + " count DECIMAL(14,3), goods_qua DECIMAL(14,3), base_unit VARCHAR(32), pro_data VARCHAR(32))");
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
     * 在临时 schema 里造一份业务视图 {@code wv_stock}：按生产视图的分组与过滤口径。
     * 生产视图把数量 cast 成 SIGNED，这里保留同样的整数语义。
     */
    private static void createBusinessView(Statement st) throws Exception {
        st.execute("CREATE VIEW wv_stock AS SELECT ku_wei_bian_ma, bin_id, cus_code, goods_id,"
                + " goods_pro_data, base_unit, CAST(SUM(qty) AS SIGNED) AS base_goodscount,"
                + " CAST(SUM(gqua) AS SIGNED) AS goods_qua FROM ("
                + " SELECT up.ku_wei_bian_ma AS ku_wei_bian_ma, TRIM(up.bin_id) AS bin_id, up.cus_code AS cus_code,"
                + " up.goods_id AS goods_id, IFNULL(up.goods_pro_data,'') AS goods_pro_data,"
                + " IFNULL(up.base_unit, up.goods_unit) AS base_unit, up.base_goodscount AS qty, up.goods_qua AS gqua"
                + " FROM wm_to_up_goods up JOIN md_bin mb ON mb.ku_wei_bian_ma = up.ku_wei_bian_ma"
                + " WHERE TO_DAYS(up.create_date) = TO_DAYS(NOW())"
                + " UNION ALL"
                + " SELECT dn.ku_wei_bian_ma, TRIM(dn.bin_id_from), dn.cus_code, dn.goods_id,"
                + " IFNULL(dn.goods_pro_data,''), IFNULL(dn.base_unit, dn.goods_unit), 0 - dn.base_goodscount,"
                + " 0 - dn.goods_quaok"
                + " FROM wm_to_down_goods dn JOIN md_bin mb ON mb.ku_wei_bian_ma = dn.ku_wei_bian_ma"
                + " WHERE TO_DAYS(dn.create_date) = TO_DAYS(NOW())"
                + " UNION ALL"
                + " SELECT hs.ku_wei_bian_ma, TRIM(hs.bin_id), hs.cus_code, hs.goods_id, IFNULL(hs.pro_data,''),"
                + " hs.base_unit, hs.count, hs.goods_qua FROM wm_his_stock_data hs"
                + " JOIN md_bin mb ON mb.ku_wei_bian_ma = hs.ku_wei_bian_ma"
                + " UNION ALL"
                + " SELECT om.bin_id, TRIM(om.tin_id), om.cus_code, om.goods_id, IFNULL(om.pro_data,''),"
                + " IFNULL(om.base_unit, om.goods_unit), 0 - om.base_goodscount, 0 - om.qm_ok_quat"
                + " FROM wm_om_qm_i om"
                + " JOIN md_bin mb ON mb.ku_wei_bian_ma = om.bin_id WHERE om.bin_sta IN ('N','I')"
                + " UNION ALL"
                + " SELECT iq.bin_id, TRIM(iq.tin_id), iq.cus_code, iq.goods_id, IFNULL(iq.pro_data,''),"
                + " IFNULL(iq.base_unit, iq.goods_unit), iq.base_goodscount, iq.goods_qua FROM wm_in_qm_i iq"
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

    @Configuration
    @EnableTransactionManagement
    @org.mybatis.spring.annotation.MapperScan(
            basePackageClasses = {S1LedgerMapper.class, S1ReconcileMapper.class},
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
        public S1ReconcileProperties s1ReconcileProperties() {
            S1ReconcileProperties reconcileProperties = new S1ReconcileProperties();
            reconcileProperties.setEnabled(true);
            reconcileProperties.setWarehouse(WAREHOUSE);
            return reconcileProperties;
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
    }
}
