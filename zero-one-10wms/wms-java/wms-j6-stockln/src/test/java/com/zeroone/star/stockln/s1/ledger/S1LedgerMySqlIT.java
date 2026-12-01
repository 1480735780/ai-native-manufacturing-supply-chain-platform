package com.zeroone.star.stockln.s1.ledger;

import com.zeroone.star.stockln.entity.WmToUpGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import com.zeroone.star.project.s1.ledger.S1LedgerMapper;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：M2 账本记账核心 · 真实 MySQL 集成验证。
 * </p>
 *
 * <p>
 * 与 {@code S1LedgerServiceTest}（Mockito 单测）的分工：单测证明"编排逻辑对"，本类证明
 * "在真库上语义也对"——{@code SELECT ... FOR UPDATE} 的行锁真能串行、{@code DECIMAL(14,3)}
 * 真会按精度存、{@code uk_ledger_biz_idem} 真能挡住重复记账、{@code @Transactional} 真能整体回滚。
 * </p>
 *
 * <p>
 * 安全边界（三条）：
 * </p>
 * <ol>
 *     <li>只在独立 schema {@code s1_ledger_it} 里建表，跑完销毁；<b>绝不写入 {@code zo_wms}</b>。</li>
 *     <li>类名以 {@code IT} 结尾，surefire 默认包含规则（{@code *Test}/{@code Test*}）不会选中它，
 *     例行的 {@code mvn test} 不依赖数据库、不受影响。</li>
 *     <li>连不上库时用 {@link org.junit.jupiter.api.Assumptions#assumeTrue} 整类跳过，
 *     而不是失败——离线环境应该"跳过"，不该"红"。</li>
 * </ol>
 *
 * <p>
 * 运行方式：
 * </p>
 * <pre>
 * mvn -o -pl wms-j6-stockln -am test '-DskipTests=false' \
 *     '-Dtest=S1LedgerMySqlIT' '-Dsurefire.failIfNoSpecifiedTests=false'
 * </pre>
 *
 * <p>
 * 可用 {@code -Ds1.it.host/-Ds1.it.port/-Ds1.it.user/-Ds1.it.password} 覆盖连接参数，
 * 默认取 dev 库 192.168.89.128:3306 root/123456。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("M2 账本记账核心 · 真实 MySQL 集成验证")
class S1LedgerMySqlIT {

    private static final String IT_SCHEMA = "s1_ledger_it";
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
    private static S1PutawayLedgerHook hook;
    private static JdbcTemplate jdbc;
    private static List<String> zoWmsTablesBefore;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        // 先拍开发库快照，再建临时 schema：这个顺序能在建表前就发现"脚本指向 zo_wms"的错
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
        hook = context.getBean(S1PutawayLedgerHook.class);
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
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("首次上架：建余额行 + 写流水，DECIMAL(14,3) 按三位小数落库")
    void putawayCreatesBalanceAndLedger() {
        S1LedgerResult result = service.post(onHand(S1LedgerOp.PUTAWAY, "10", "UP:1001"));

        assertTrue(result.getLedgerId() > 0, "流水号应由数据库自增生成");
        assertEquals("10.000", qty("physical_qty"), "实物量应以三位小数落库");
        assertEquals("1", qty("version"), "首次建行版本号应取 DDL 默认值 1");
        assertEquals("LEGACY", text("lot_trust_level"), "建行应落保守档 LEGACY");
        assertEquals("OK", text("reconcile_status"), "建行对账状态应为 OK");
        assertEquals("KG", text("base_unit"));
        assertEquals(1, ledgerCount("UP:1001"));
        assertEquals("PUTAWAY", ledgerText("UP:1001", "op_type"));
        assertEquals("10.000", ledgerText("UP:1001", "delta_qty"));
    }

    @Test
    @DisplayName("同一 biz_idem_key 重放：不二次记账，返回原流水号")
    void replaySameBizKeyIsIdempotent() {
        S1LedgerResult first = service.post(onHand(S1LedgerOp.PUTAWAY, "10", "UP:1002"));
        S1LedgerResult again = service.post(onHand(S1LedgerOp.PUTAWAY, "10", "UP:1002"));

        assertTrue(again.isReplayed(), "第二次应判定为重放");
        assertEquals(first.getLedgerId(), again.getLedgerId(), "重放应返回同一流水号");
        assertEquals("10.000", qty("physical_qty"), "重放不得再次加量");
        assertEquals(1, ledgerCount("UP:1002"), "唯一键应挡住第二条流水");
    }

    @Test
    @DisplayName("占用与释放：RELEASE 超发被拦截，事务整体回滚不留脏数据")
    void allocateAndReleaseGuardRollsBack() {
        service.post(onHand(S1LedgerOp.PUTAWAY, "10", "UP:1003"));
        service.post(onHand(S1LedgerOp.ALLOCATE, "10", "ALLOC:1003"));
        assertEquals("10.000", qty("allocated_outbound_qty"));

        service.post(onHand(S1LedgerOp.RELEASE, "4", "REL:1003-A"));
        assertEquals("6.000", qty("allocated_outbound_qty"));

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(onHand(S1LedgerOp.RELEASE, "7", "REL:1003-B")),
                "释放 7 会让占用变负，应被口径拦截");
        assertTrue(ex.getMessage().contains("allocated_outbound_qty"), ex.getMessage());

        assertEquals("6.000", qty("allocated_outbound_qty"), "被拦截的那笔不得部分生效");
        assertEquals(0, ledgerCount("REL:1003-B"), "被拦截的那笔不得留下流水");
    }

    @Test
    @DisplayName("下架双边：在库桶减实物+减占用，在途桶只记物理量，回单扣减只动在途")
    void transferOutAndDeductAcrossBuckets() {
        service.post(onHand(S1LedgerOp.PUTAWAY, "10", "UP:1004"));
        service.post(onHand(S1LedgerOp.ALLOCATE, "4", "ALLOC:1004"));
        service.post(onHand(S1LedgerOp.TRANSFER_OUT, "4", "DOWN:1004"));

        assertEquals("6.000", qty("physical_qty"), "下架后实物量应减少");
        assertEquals("0.000", qty("allocated_outbound_qty"), "下架应同时吃掉这笔占用");

        service.post(inTransit(S1LedgerOp.TRANSFER_IN, "4", "DOWN:1004-IN"));
        assertEquals("4.000", qtyInTransit("physical_qty"));
        assertEquals("0.000", qtyInTransit("allocated_outbound_qty"), "在途桶不允许有占用");

        service.post(inTransit(S1LedgerOp.DEDUCT, "2", "RECEIPT:1004"));
        assertEquals("2.000", qtyInTransit("physical_qty"));

        assertThrows(S1LedgerViolationException.class,
                () -> service.post(inTransit(S1LedgerOp.RESERVE_HIGH, "1", "RES:1004")),
                "在途桶不允许预留");
    }

    @Test
    @DisplayName("高门槛预留：UNKNOWN 渠道被拒（I-5），失败不留痕")
    void highGateRejectsUnknownChannel() {
        service.post(onHand(S1LedgerOp.PUTAWAY, "5", "UP:1005"));

        S1LedgerCommand unknown = S1LedgerCommand.builder()
                .op(S1LedgerOp.RESERVE_HIGH).key(onHandKey())
                .qty("2").baseUnit("KG").channelCode("UNKNOWN")
                .bizIdemKey("RES:1005-U").operatorId("it-runner").build();

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(unknown));
        assertTrue(ex.getMessage().contains("UNKNOWN"), ex.getMessage());
        assertEquals("0.000", qty("reserved_high_qty"), "被拒的预留不得生效");
        assertEquals(0, ledgerCount("RES:1005-U"));

        service.post(S1LedgerCommand.builder()
                .op(S1LedgerOp.RESERVE_HIGH).key(onHandKey())
                .qty("2").baseUnit("KG").channelCode("JD_SELF")
                .bizIdemKey("RES:1005-OK").operatorId("it-runner").build());
        assertEquals("2.000", qty("reserved_high_qty"), "合法渠道应正常预留");
    }

    @Test
    @DisplayName("并发写同一批次：行锁串行化，实物量不丢更新")
    void concurrentPostsDoNotLoseUpdates() throws Exception {
        service.post(onHand(S1LedgerOp.PUTAWAY, "1", "UP:1006-BASE"));

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<S1LedgerResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(new Callable<S1LedgerResult>() {
                    @Override
                    public S1LedgerResult call() throws Exception {
                        start.await(10, TimeUnit.SECONDS);
                        return service.post(onHand(S1LedgerOp.PUTAWAY, "1", "UP:1006-" + index));
                    }
                }));
            }
            start.countDown();
            for (Future<S1LedgerResult> future : futures) {
                assertNotNull(future.get(60, TimeUnit.SECONDS), "并发记账不应抛异常");
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals("5.000", qty("physical_qty"), "4 笔并发各加 1，加基数 1，应恰好为 5");
        assertEquals(5, ledgerCount("UP:1006"), "5 笔流水都应落库");
        assertEquals("5", qty("version"), "版本号应被推进 5 次（1 建行 + 4 更新）");
    }

    @Test
    @DisplayName("数量精度：三位以内接受，第四位直接拒绝而不是四舍五入")
    void qtyScaleIsStrict() {
        service.post(onHand(S1LedgerOp.PUTAWAY, "0.001", "UP:1007"));
        assertEquals("0.001", qty("physical_qty"));

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> service.post(onHand(S1LedgerOp.PUTAWAY, "1.2345", "UP:1007-BAD")));
        assertTrue(ex.getMessage().contains("3 位小数"), ex.getMessage());
        assertEquals("0.001", qty("physical_qty"), "被拒的数量不得落库");
        assertEquals(0, ledgerCount("UP:1007-BAD"));
    }


    @Test
    @DisplayName("上架钩子：wm_to_up_goods 的一行 -> 真库余额 + 1 条 PUTAWAY 流水，重放不二次加量")
    void hookPostsPutawayThroughRealTables() {
        WmToUpGoods up = shelfRow();
        up.setBaseGoodscount("2.5");

        hook.afterUpGoodsInserted(up);
        hook.afterUpGoodsInserted(up);

        assertEquals("2.500", qty("physical_qty"), "钩子应把上架数量写进余额");
        assertEquals(1, ledgerCount("UP:IT-UP-9001"), "同一 upGoods 重放不得写第二条流水");
        assertEquals("PUTAWAY", ledgerText("UP:IT-UP-9001", "op_type"));
        assertEquals("2.500", ledgerText("UP:IT-UP-9001", "delta_qty"));
        assertEquals("it-hook", ledgerText("UP:IT-UP-9001", "operator_id"));
    }

    @Test
    @DisplayName("上架钩子：缺计量单位时拒绝记账且一行不落")
    void hookRejectsRowWithoutUnit() {
        WmToUpGoods up = shelfRow();
        up.setBaseUnit("");
        up.setGoodsUnit("");

        S1LedgerViolationException ex = assertThrows(S1LedgerViolationException.class,
                () -> hook.afterUpGoodsInserted(up));
        assertTrue(ex.getMessage().contains("计量单位"), ex.getMessage());
        assertEquals(0, countOf("s1_stock_lot_balance"), "失败的记账不得留下余额行");
        assertEquals(0, countOf("s1_stock_reservation_ledger"), "失败的记账不得留下流水");
    }

    private static WmToUpGoods shelfRow() {
        WmToUpGoods up = new WmToUpGoods();
        up.setId("IT-UP-9001");
        up.setKuWeiBianMa(LOCATION);
        up.setBinId("");
        up.setCusCode(CUS);
        up.setGoodsId(GOODS);
        up.setGoodsBatch(BATCH);
        up.setGoodsProData(PRO);
        up.setBaseUnit("KG");
        up.setGoodsUnit("KG");
        up.setBaseGoodscount("1");
        up.setGoodsQua("1");
        up.setOrderId("IM-9001");
        up.setCreateBy("it-hook");
        return up;
    }

    // ---------------------------------------------------------------- 命令构造

    private static S1LotKey onHandKey() {
        return S1LotKey.builder()
                .warehouseCode(WAREHOUSE).storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(LOCATION).palletId("")
                .cusCode(CUS).goodsId(GOODS).goodsBatch(BATCH).proData(PRO)
                .build();
    }

    private static S1LedgerCommand onHand(S1LedgerOp op, String qty, String bizIdemKey) {
        return S1LedgerCommand.builder()
                .op(op).key(onHandKey()).qty(qty).baseUnit("KG")
                .bizIdemKey(bizIdemKey).operatorId("it-runner").build();
    }

    private static S1LedgerCommand inTransit(S1LedgerOp op, String qty, String bizIdemKey) {
        S1LotKey key = S1LotKey.builder()
                .warehouseCode(WAREHOUSE).storageBucket(S1LedgerPosting.BUCKET_IN_TRANSIT)
                .locationCode(LOCATION).palletId("")
                .cusCode(CUS).goodsId(GOODS).goodsBatch(BATCH).proData(PRO)
                .build();
        return S1LedgerCommand.builder()
                .op(op).key(key).qty(qty).baseUnit("KG")
                .bizIdemKey(bizIdemKey).operatorId("it-runner").build();
    }

    // ---------------------------------------------------------------- 断言辅助

    private static String qty(String column) {
        BigDecimal value = jdbc.queryForObject(
                "SELECT " + column + " FROM s1_stock_lot_balance WHERE storage_bucket = ? AND location_code = ?",
                BigDecimal.class, S1LedgerPosting.BUCKET_ON_HAND, LOCATION);
        return value == null ? null : value.toPlainString();
    }

    private static String qtyInTransit(String column) {
        BigDecimal value = jdbc.queryForObject(
                "SELECT " + column + " FROM s1_stock_lot_balance WHERE storage_bucket = ?",
                BigDecimal.class, S1LedgerPosting.BUCKET_IN_TRANSIT);
        return value == null ? null : value.toPlainString();
    }

    private static String text(String column) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM s1_stock_lot_balance WHERE storage_bucket = ?",
                String.class, S1LedgerPosting.BUCKET_ON_HAND);
    }

    private static int ledgerCount(String prefix) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM s1_stock_reservation_ledger WHERE biz_idem_key LIKE ?",
                Integer.class, prefix + "%");
        return count == null ? 0 : count;
    }

    private static String ledgerText(String bizIdemKey, String column) {
        Object value = jdbc.queryForObject(
                "SELECT " + column + " FROM s1_stock_reservation_ledger WHERE biz_idem_key = ?",
                Object.class, bizIdemKey);
        return value == null ? null : value.toString();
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
        // 迁移脚本里写的是 USE `zo_wms`;（带反引号），这里必须一并替换，
        // 否则 CREATE TABLE 会落到开发库——这正是第一版集成测试踩的坑。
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
            return properties;
        }

        @Bean
        public S1LedgerService s1LedgerService(S1LedgerMapper mapper, S1LedgerProperties properties) {
            return new S1LedgerService(mapper, properties);
        }

        @Bean
        public S1PutawayLedgerHook s1PutawayLedgerHook(S1LedgerService service, S1LedgerProperties properties) {
            return new S1PutawayLedgerHook(service, properties);
        }
    }
}
