package com.zeroone.star.outgoodsmanage.s1.ledger;

import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerMapper;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.apache.ibatis.session.SqlSessionFactory;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TRANSFER_OUT + TRANSFER_IN 写点钩子的真实 MySQL 集成验证。
 *
 * <p>
 * 单元测试证明「命令长什么样」，这里证明「落到库里之后账对不对」：
 * 下架把量从在库搬到在途、总量守恒、重放不二次搬、没占用就先搬会被拦、
 * 以及<b>第二条流水失败时第一条必须跟着回滚</b>（双边原子性）。
 * </p>
 *
 * <p>
 * 为什么放在 j7：钩子与落点都在 {@code wms-j7-outgoodsmanage}，j6 依赖不到它。
 * 账本本身在 {@code wms-common}，两个模块各验各的写点。
 * </p>
 *
 * <p>
 * 安全边界与 {@code S1AllocateLedgerMySqlIT} 同款：只建临时 schema {@code s1_transfer_it}，
 * DDL 直接读仓库两份迁移脚本（只换 {@code USE} 目标），跑完 DROP，并断言
 * {@code zo_wms} 中 {@code s1_stock*} 表清单前后一致。连不上库时整类跳过。
 * </p>
 */
@DisplayName("M2 TRANSFER 钩子 · 真实 MySQL 集成验证")
class S1TransferLedgerMySqlIT {

    private static final String IT_SCHEMA = "s1_transfer_it";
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
    private static final String PALLET = "IT-BIN-FROM";
    private static final String UNIT = "KG";

    private static AnnotationConfigApplicationContext context;
    private static S1LedgerService service;
    private static S1TransferLedgerHook hook;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static List<String> zoWmsTablesBefore;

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

        service = context.getBean(S1LedgerService.class);
        hook = context.getBean(S1TransferLedgerHook.class);
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

        System.out.println("[IT-TRANSFER] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，开发库 zo_wms 中 s1_stock* 表数=" + zoWmsTablesBefore.size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (jdbc != null) {
            System.out.println("[IT-TRANSFER] 销毁前行数：余额=" + countOf("s1_stock_lot_balance")
                    + "，流水=" + countOf("s1_stock_reservation_ledger")
                    + "，zo_wms 中 s1_stock* 表数=" + snapshotZoWmsLedgerTables().size());
        }
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT-TRANSFER] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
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
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("下架搬运：在库减、在途增，两侧总量守恒")
    void transferMovesStockToInTransit() {
        putaway("20");
        allocate("20");

        assertTrue(hook.afterDownPick(downRow("YC-DOWN-9001"), "20", "it-down"));

        String onHand = qtyOf(S1LedgerPosting.BUCKET_ON_HAND, "physical_qty");
        String inTransit = qtyOf(S1LedgerPosting.BUCKET_IN_TRANSIT, "physical_qty");
        assertEquals("0.000", onHand, "在库应清零");
        assertEquals("20.000", inTransit, "在途应记满");
        assertEquals(0, new BigDecimal(onHand).add(new BigDecimal(inTransit)).compareTo(new BigDecimal("20")),
                "在库 + 在途必须等于搬之前的在库量（不变量 I-2 总量守恒），实际 " + onHand + " + " + inTransit);
    }

    @Test
    @DisplayName("两条流水落库：op_type 分别 OUT/IN，bucket 与幂等键成对")
    void bothLegsAreRecordedWithPairedKeys() {
        putaway("20");
        allocate("20");

        hook.afterDownPick(downRow("YC-DOWN-9002"), "20", "it-down");

        assertEquals("TRANSFER_OUT", ledgerText("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9002", "op_type"));
        assertEquals(S1LedgerPosting.BUCKET_ON_HAND,
                ledgerText("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9002", "storage_bucket"));
        assertEquals("20.000", ledgerText("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9002", "delta_qty"));
        assertEquals("TRANSFER_IN", ledgerText("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9002", "op_type"));
        assertEquals(S1LedgerPosting.BUCKET_IN_TRANSIT,
                ledgerText("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9002", "storage_bucket"));
        assertEquals("it-down", ledgerText("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9002", "operator_id"));
        assertEquals(LOCATION, ledgerText("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9002", "location_code"));
        assertEquals(PALLET, ledgerText("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9002", "pallet_id"),
                "pallet_id 必须取 bin_id_from（源托盘码）");
    }

    @Test
    @DisplayName("同一行重复下架：两侧幂等键各自命中，不二次搬运")
    void replayDoesNotDoubleTransfer() {
        putaway("20");
        allocate("20");

        hook.afterDownPick(downRow("YC-DOWN-9003"), "20", "it-down-A");
        hook.afterDownPick(downRow("YC-DOWN-9003"), "20", "it-down-B");

        assertEquals("0.000", qtyOf(S1LedgerPosting.BUCKET_ON_HAND, "physical_qty"));
        assertEquals("20.000", qtyOf(S1LedgerPosting.BUCKET_IN_TRANSIT, "physical_qty"),
                "重放不得把在途记两遍");
        assertEquals(1, ledgerCount("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9003"));
        assertEquals(1, ledgerCount("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9003"));
    }

    @Test
    @DisplayName("没先占用就下架：占用会被扣成负数，被口径拦下且不留痕")
    void transferWithoutAllocateIsRejected() {
        putaway("20");

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterDownPick(downRow("YC-DOWN-9004"), "20", "it-down"),
                "TRANSFER_OUT 会同时扣占用，没占用就会扣成负数");
        assertTrue(ex.getMessage().contains("不能为负"), ex.getMessage());

        assertEquals("20.000", qtyOf(S1LedgerPosting.BUCKET_ON_HAND, "physical_qty"),
                "被拦下的那笔不得部分生效");
        assertEquals(0, ledgerCount("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9004"),
                "失败的那笔不得留下 OUT 流水（上架那笔 PUTAWAY 流水仍在，故不能按总行数断言）");
        assertEquals(0, ledgerCount("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9004"),
                "失败的那笔不得留下 IN 流水");
    }

    @Test
    @DisplayName("只改状态不搬货：数量未提交时账本一行不动")
    void statusOnlyTransitionLeavesLedgerUntouched() {
        putaway("20");

        assertFalse(hook.afterDownPick(downRow("YC-DOWN-9005"), null, "it-down"));
        assertFalse(hook.afterDownPick(downRow("YC-DOWN-9005"), "", "it-down"));

        assertEquals("20.000", qtyOf(S1LedgerPosting.BUCKET_ON_HAND, "physical_qty"));
        assertEquals(0, ledgerCount("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9005"),
                "纯状态跃迁不是库存搬运，不该有 OUT 流水（上架那笔 PUTAWAY 流水仍在，故不能按总行数断言）");
        assertEquals(0, ledgerCount("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9005"),
                "纯状态跃迁不该有 IN 流水");
    }

    @Test
    @DisplayName("双边原子性：第二条流水失败时，第一条必须跟着回滚")
    void secondLegFailureRollsBackFirstLeg() {
        putaway("20");
        allocate("20");
        // 让在途那一侧的单位与命令不一致：OUT 能成功，IN 必然在单位校验上失败。
        insertForeignUnitInTransitRow("BOX");

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> tx.executeWithoutResult(status ->
                        hook.afterDownPick(downRow("YC-DOWN-9006"), "20", "it-down")));
        assertTrue(ex.getMessage().contains("计量单位不一致"), ex.getMessage());

        assertEquals("20.000", qtyOf(S1LedgerPosting.BUCKET_ON_HAND, "physical_qty"),
                "IN 失败后 OUT 必须回滚，在库量应回到 20");
        assertEquals(0, ledgerCount("TRANSFER_OUT:wm_to_down_goods:YC-DOWN-9006"),
                "OUT 的流水必须跟着回滚，不能留半对");
        assertEquals(0, ledgerCount("TRANSFER_IN:wm_to_down_goods:YC-DOWN-9006"));
    }

    // ---------------------------------------------------------------- 数据构造

    /** 先把货上架，给下架一个可搬运的实物量基数。 */
    private static void putaway(String qty) {
        service.post(S1LedgerCommand.builder()
                .op(S1LedgerOp.PUTAWAY).key(onHandKey()).qty(qty).baseUnit(UNIT)
                .bizIdemKey("UP:IT-BASE-" + qty).operatorId("it-putaway").build());
    }

    /** 下架前必须先占用：TRANSFER_OUT 会同时吃掉 allocated，没占用就会扣成负数。 */
    private static void allocate(String qty) {
        service.post(S1LedgerCommand.builder()
                .op(S1LedgerOp.ALLOCATE).key(onHandKey()).qty(qty).baseUnit(UNIT)
                .bizIdemKey("ALLOCATE:wm_om_qm_i:IT-OM-" + qty).operatorId("it-alloc").build());
    }

    private static WmToDownGoods downRow(String id) {
        WmToDownGoods row = new WmToDownGoods();
        row.setId(id);
        row.setOrderId("OM-2026-0001");
        row.setCusCode(CUS);
        row.setGoodsId(GOODS);
        row.setKuWeiBianMa(LOCATION);
        row.setBinIdFrom(PALLET);
        row.setBinIdTo("IT-BIN-TO");
        // 批次/生产日期必须与上架一致：账本按 8 列归集余额行，对不上就落到另一个 physical=0 的行上。
        row.setGoodsBatch(BATCH);
        row.setGoodsProData(PRO);
        row.setBaseUnit(UNIT);
        row.setGoodsUnit(UNIT);
        row.setBaseGoodscount("20");
        row.setGoodsQua("20");
        row.setGoodsQuaok("20");
        row.setGoodsName("集成测试商品");
        row.setImCusCode("IT-IM-CUS");
        return row;
    }

    private static S1LotKey onHandKey() {
        return lotKey(S1LedgerPosting.BUCKET_ON_HAND);
    }

    private static S1LotKey lotKey(String bucket) {
        return S1LotKey.builder()
                .warehouseCode(WAREHOUSE).storageBucket(bucket)
                .locationCode(LOCATION).palletId(PALLET)
                .cusCode(CUS).goodsId(GOODS).goodsBatch(BATCH).proData(PRO)
                .build();
    }

    /** 预置一行单位不同的在途余额，用来把第二条流水逼到失败路径。 */
    private static void insertForeignUnitInTransitRow(String baseUnit) {
        jdbc.update("INSERT INTO s1_stock_lot_balance ("
                        + "warehouse_code, storage_bucket, location_code, pallet_id, cus_code, goods_id,"
                        + " goods_batch, pro_data, base_unit, lot_trust_level,"
                        + " physical_qty, reserved_high_qty, reserved_mid_qty, locked_temp_qty,"
                        + " allocated_outbound_qty, reconcile_status, version, updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,'LEGACY',0,0,0,0,0,'OK',1,CURRENT_TIMESTAMP(3))",
                WAREHOUSE, S1LedgerPosting.BUCKET_IN_TRANSIT, LOCATION, PALLET, CUS, GOODS,
                BATCH, PRO, baseUnit);
    }

    // ---------------------------------------------------------------- 断言辅助

    private static String qtyOf(String bucket, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM s1_stock_lot_balance"
                + " WHERE warehouse_code = ? AND storage_bucket = ? AND location_code = ?"
                + " AND pallet_id = ? AND cus_code = ? AND goods_id = ? AND goods_batch = ? AND pro_data = ?",
                String.class, WAREHOUSE, bucket, LOCATION, PALLET, CUS, GOODS, BATCH, PRO);
    }

    private static int ledgerCount(String bizIdemKey) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM s1_stock_reservation_ledger WHERE biz_idem_key = ?",
                Integer.class, bizIdemKey);
        return n == null ? 0 : n;
    }

    private static String ledgerText(String bizIdemKey, String column) {
        return jdbc.queryForObject("SELECT " + column
                + " FROM s1_stock_reservation_ledger WHERE biz_idem_key = ?", String.class, bizIdemKey);
    }

    private static int countOf(String table) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (Exception ex) {
            System.out.println("[IT-TRANSFER] 连接失败，整类跳过：" + ex.getMessage());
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
            List<String> created = tablesOf(conn, IT_SCHEMA);
            if (!created.contains("s1_stock_lot_balance")
                    || !created.contains("s1_stock_reservation_ledger")) {
                throw new IllegalStateException("建表后 " + IT_SCHEMA + " 里没有预期的两张表：" + created);
            }
            System.out.println("[IT-TRANSFER] 已按仓库迁移脚本在 " + IT_SCHEMA + " 建好两张表：" + created);
        }
        List<String> zoWmsAfterDdl = snapshotZoWmsLedgerTables();
        if (!zoWmsAfterDdl.equals(zoWmsTablesBefore)) {
            dropSchema();
            throw new IllegalStateException("建表期间 zo_wms 的 s1_stock* 表发生了变化（"
                    + zoWmsTablesBefore + " → " + zoWmsAfterDdl + "），已销毁临时 schema 并中止");
        }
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
            System.out.println("[IT-TRANSFER] 已销毁临时 schema " + IT_SCHEMA);
        } catch (Exception ex) {
            System.out.println("[IT-TRANSFER] 销毁 schema 失败（请手工清理 " + IT_SCHEMA + "）：" + ex.getMessage());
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
            System.out.println("[IT-TRANSFER] 读取 zo_wms 表清单失败：" + ex.getMessage());
        }
        return tables;
    }

    // ---------------------------------------------------------------- Spring 装配

    /**
     * 最小化装配：不启 Spring Boot，只装数据源 + MyBatis + 事务代理，
     * 让 {@link S1LedgerService#post} 的 {@code @Transactional} 真的经过 Spring 代理。
     */
    @Configuration
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = S1LedgerMapper.class, sqlSessionFactoryRef = "itSqlSessionFactory")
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
            S1LedgerProperties properties = new S1LedgerProperties();
            properties.setEnabled(true);
            properties.setMaxOptimisticRetries(3);
            properties.setDefaultOperator("it-runner");
            properties.setWarehouse(WAREHOUSE);
            return properties;
        }

        @Bean
        public S1LedgerService s1LedgerService(S1LedgerMapper mapper, S1LedgerProperties properties) {
            return new S1LedgerService(mapper, properties);
        }

        @Bean
        public S1TransferLedgerHook s1TransferLedgerHook(S1LedgerService service, S1LedgerProperties properties) {
            return new S1TransferLedgerHook(service, properties);
        }
    }
}
