package com.zeroone.star.outgoodsmanage.s1.ledger;

import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ALLOCATE 写点钩子的真实 MySQL 集成验证。
 *
 * <p>
 * 单元测试证明的是「命令长什么样」，这里证明的是「落到库里之后账对不对」：
 * 分波次只加占用不动实物量、同一行重放不二次加量、超占被库级口径拦下且不留痕。
 * </p>
 *
 * <p>
 * 为什么不放在 j6 的 {@code S1LedgerMySqlIT} 里：{@code wms-j6-stockln} 不依赖
 * {@code wms-j7-outgoodsmanage}，钩子类在 j7，跨不过去。账本本身在 {@code wms-common}，
 * 两个模块都能用，所以两边各验各的写点。
 * </p>
 *
 * <p>
 * 安全边界与 j6 同款：只在临时 schema {@code s1_alloc_it} 建表，DDL 直接读仓库两份迁移脚本
 * （只换 {@code USE} 目标），跑完 DROP，并断言 {@code zo_wms} 中 {@code s1_stock*} 表数前后一致。
 * 连不上库时 {@code assumeTrue} 整类跳过。类名以 {@code IT} 结尾，surefire 默认不选它。
 * </p>
 */
@DisplayName("M2 ALLOCATE 钩子 · 真实 MySQL 集成验证")
class S1AllocateLedgerMySqlIT {

    private static final String IT_SCHEMA = "s1_alloc_it";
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

    private static AnnotationConfigApplicationContext context;
    private static S1LedgerService service;
    private static S1AllocateLedgerHook hook;
    private static JdbcTemplate jdbc;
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
        hook = context.getBean(S1AllocateLedgerHook.class);
        jdbc = new JdbcTemplate(dataSource);

        System.out.println("[IT-ALLOC] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，开发库 zo_wms 中 s1_stock* 表数=" + zoWmsTablesBefore.size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (jdbc != null) {
            System.out.println("[IT-ALLOC] 销毁前行数：余额=" + countOf("s1_stock_lot_balance")
                    + "，流水=" + countOf("s1_stock_reservation_ledger")
                    + "，zo_wms 中 s1_stock* 表数=" + snapshotZoWmsLedgerTables().size());
        }
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT-ALLOC] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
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
    @DisplayName("分波次占用：实物量不动、占用增加，流水 op_type=ALLOCATE")
    void allocateKeepsPhysicalAndRaisesOccupancy() {
        putaway("20");

        assertTrue(hook.afterWaveGenerated(task("WM-OM-QM-9001", "12"), "it-wave"));

        assertEquals("20.000", qty("physical_qty"), "分波次不得动实物量，货还在架上");
        assertEquals("12.000", qty("allocated_outbound_qty"), "分波次应把这笔量占住");
        assertEquals(1, ledgerCount("ALLOCATE:wm_om_qm_i:WM-OM-QM-9001"));
        assertEquals("ALLOCATE", ledgerText("ALLOCATE:wm_om_qm_i:WM-OM-QM-9001", "op_type"));
        assertEquals("12.000", ledgerText("ALLOCATE:wm_om_qm_i:WM-OM-QM-9001", "delta_qty"));
        assertEquals("it-wave", ledgerText("ALLOCATE:wm_om_qm_i:WM-OM-QM-9001", "operator_id"));
    }

    @Test
    @DisplayName("同一行重复分波次（换了新波次）：幂等键命中，不二次加量")
    void replayDoesNotDoubleAllocate() {
        putaway("20");

        hook.afterWaveGenerated(task("WM-OM-QM-9002", "5"), "it-wave-A");
        // 第二次分波次会生成新的 wave_id，但业务主键没变 → 幂等键相同
        WmOmQmI again = task("WM-OM-QM-9002", "5");
        again.setWaveId("BC20991231235959");
        hook.afterWaveGenerated(again, "it-wave-B");

        assertEquals("5.000", qty("allocated_outbound_qty"), "重放不得把占用记两遍");
        assertEquals(1, ledgerCount("ALLOCATE:wm_om_qm_i:WM-OM-QM-9002"));
    }

    @Test
    @DisplayName("超占：占用合计超过实物量时被拦下，余额与流水都不留痕")
    void overAllocationIsRejectedWithoutTrace() {
        putaway("10");

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterWaveGenerated(task("WM-OM-QM-9003", "12"), "it-wave"),
                "占用 12 > 实物 10，应被口径拦下");
        assertTrue(ex.getMessage().contains("占用量超过实物量"), ex.getMessage());

        assertEquals("0.000", qty("allocated_outbound_qty"), "被拦下的那笔不得部分生效");
        assertEquals(0, ledgerCount("ALLOCATE:wm_om_qm_i:WM-OM-QM-9003"));
    }

    @Test
    @DisplayName("已确认下架（bin_sta=Y）的行不记账，库里一行不落")
    void confirmedRowIsSkipped() {
        putaway("10");

        WmOmQmI confirmed = task("WM-OM-QM-9004", "3");
        confirmed.setBinSta("Y");

        assertTrue(!hook.afterWaveGenerated(confirmed, "it-wave"), "Y 态不应产生占用");
        assertEquals("0.000", qty("allocated_outbound_qty"));
        assertEquals(0, ledgerCount("ALLOCATE:wm_om_qm_i:WM-OM-QM-9004"),
                "Y 态的行不得留下 ALLOCATE 流水（上架那笔 PUTAWAY 流水仍在，故不能按总行数断言）");
    }

    @Test
    @DisplayName("先占后下架：TRANSFER_OUT 同时吃实物量与占用，账不串")
    void transferOutConsumesBothSides() {
        putaway("20");
        hook.afterWaveGenerated(task("WM-OM-QM-9005", "6"), "it-wave");

        service.post(S1LedgerCommand.builder()
                .op(S1LedgerOp.TRANSFER_OUT).key(onHandKey()).qty("6").baseUnit("KG")
                .bizIdemKey("DOWN:WM-OM-QM-9005").operatorId("it-down").build());

        assertEquals("14.000", qty("physical_qty"), "下架后实物量减少");
        assertEquals("0.000", qty("allocated_outbound_qty"), "下架应同时吃掉这笔占用");
    }

    // ---------------------------------------------------------------- 数据构造

    /** 先把货上架，给 ALLOCATE 一个可占用的实物量基数（真实现场也是先上架再分波次）。 */
    private static void putaway(String qty) {
        service.post(S1LedgerCommand.builder()
                .op(S1LedgerOp.PUTAWAY).key(onHandKey()).qty(qty).baseUnit("KG")
                .bizIdemKey("UP:IT-BASE-" + qty).operatorId("it-putaway").build());
    }

    private static WmOmQmI task(String id, String baseGoodscount) {
        WmOmQmI row = new WmOmQmI();
        row.setId(id);
        row.setOmNoticeId("OM-" + id);
        row.setCusCode(CUS);
        row.setGoodsId(GOODS);
        row.setBaseUnit("KG");
        row.setGoodsUnit("KG");
        row.setBaseGoodscount(baseGoodscount);
        row.setOmQuat("1");
        row.setBinId(LOCATION);
        row.setTinId("");
        // 批次必须与上架时一致：账本按 goods_batch 归集余额行，批次对不上就会落到
        // 另一个 physical=0 的行上，被「占用量超过实物量」拦下。这是设计意图，不是缺陷。
        row.setGoodsBatch(BATCH);
        row.setProData(PRO);
        row.setBinSta("N");
        row.setWaveId("BC20261201120000");
        return row;
    }

    private static S1LotKey onHandKey() {
        return S1LotKey.builder()
                .warehouseCode(WAREHOUSE).storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(LOCATION).palletId("")
                .cusCode(CUS).goodsId(GOODS).goodsBatch(BATCH).proData(PRO)
                .build();
    }

    // ---------------------------------------------------------------- 断言辅助

    private static String qty(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM s1_stock_lot_balance", String.class);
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
            System.out.println("[IT-ALLOC] 连接失败，整类跳过：" + ex.getMessage());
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
            System.out.println("[IT-ALLOC] 已按仓库迁移脚本在 " + IT_SCHEMA + " 建好两张表：" + created);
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
        // 迁移脚本写的是 USE `zo_wms`;（带反引号），必须一并替换，否则 CREATE TABLE 落到开发库。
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
            System.out.println("[IT-ALLOC] 已销毁临时 schema " + IT_SCHEMA);
        } catch (Exception ex) {
            System.out.println("[IT-ALLOC] 销毁 schema 失败（请手工清理 " + IT_SCHEMA + "）：" + ex.getMessage());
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
            System.out.println("[IT-ALLOC] 读取 zo_wms 表清单失败：" + ex.getMessage());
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
        public S1AllocateLedgerHook s1AllocateLedgerHook(S1LedgerService service, S1LedgerProperties properties) {
            return new S1AllocateLedgerHook(service, properties);
        }
    }
}
