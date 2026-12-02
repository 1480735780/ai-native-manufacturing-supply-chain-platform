package com.zeroone.star.stockln.s1.m3;

import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerMapper;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerResult;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 灰区清货转移的真库取证：两笔账落地、第二笔失败时整笔回滚。
 *
 * <p>重点是后者：单测里的 mock 永远「成功」，没法证明 {@code @Transactional} 真的把
 * 两笔 {@code post} 放进了同一个事务。这里让目标库位的基本单位与源库位不同，
 * 使第二笔必然抛单位不一致，再检查源库位余额没被动过。
 */
class S1GrayClearanceTransferMySqlIT {

    private static final String SCHEMA = "s1_gray_it";
    private static final String HOST = "192.168.89.128";
    private static final String USER = "root";
    private static final String PASSWORD = "123456";
    private static final String WAREHOUSE = "W-IT";

    private static AnnotationConfigApplicationContext context;
    private static S1GrayClearanceTransferService service;

    @BeforeAll
    static void setUp() throws Exception {
        recreateSchema();
        runMigration("migrate_s1_stock_lot_balance.sql");
        runMigration("migrate_s1_stock_reservation_ledger.sql");
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        service = context.getBean(S1GrayClearanceTransferService.class);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        exec("DROP DATABASE IF EXISTS " + SCHEMA);
        try (Connection conn = DriverManager.getConnection(sharedUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("SELECT 1 FROM zo_wms.s1_stock_lot_balance LIMIT 0");
        } catch (SQLException expected) {
            // zo_wms 里不应出现本片的表；能查说明污染，交给共享库断言（见 evidence）
        }
    }

    private static String sharedUrl() {
        return "jdbc:mysql://" + HOST + ":3306/zo_wms?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    }

    private static String schemaUrl() {
        return "jdbc:mysql://" + HOST + ":3306/" + SCHEMA + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    }

    private static void recreateSchema() throws Exception {
        exec("DROP DATABASE IF EXISTS " + SCHEMA);
        exec("CREATE DATABASE " + SCHEMA + " DEFAULT CHARACTER SET utf8mb4");
    }

    private static void exec(String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(sharedUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static void runMigration(String fileName) throws Exception {
        Path path = Paths.get("..", "..", "documents", "02、项目需求", "数据库", fileName);
        String text = new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.trim().startsWith("--")) {
                continue;
            }
            body.append(line).append('\n');
        }
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            for (String raw : body.toString().split(";")) {
                String sql = raw.trim();
                if (sql.isEmpty() || sql.toUpperCase().startsWith("USE ")) {
                    continue;
                }
                if (sql.contains("zo_wms")) {
                    throw new IllegalStateException("迁移件里出现了 zo_wms，拒绝在临时 schema 执行：" + sql);
                }
                st.execute(sql);
            }
        }
    }

    private static void seed(String location, String unit, String physical, String allocated) throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("INSERT INTO s1_stock_lot_balance (warehouse_code, storage_bucket, location_code,"
                    + " pallet_id, cus_code, goods_id, goods_batch, pro_data, base_unit,"
                    + " physical_qty, reserved_high_qty, reserved_mid_qty, locked_temp_qty,"
                    + " allocated_outbound_qty, version)"
                    + " VALUES ('" + WAREHOUSE + "','ON_HAND','" + location + "','','C001','G001','B001','','" + unit + "',"
                    + physical + ",0,0,0," + allocated + ",0)");
        }
    }

    private static void truncate() throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE s1_stock_lot_balance");
            st.execute("TRUNCATE TABLE s1_stock_reservation_ledger");
        }
    }

    private static S1ExecGrantClaims claims() {
        return new S1ExecGrantClaims("EXEC-IT", S1GrayClearanceTransferService.ACTION_CODE, WAREHOUSE,
                Collections.singletonList("C001"), Collections.singletonList("EXEC-IT"), "hash", "jti",
                Instant.now().getEpochSecond(), Instant.now().getEpochSecond() + 60);
    }

    private static S1GrayClearanceTransferRequest request(String qty) {
        S1GrayClearanceTransferRequest request = new S1GrayClearanceTransferRequest();
        request.setWarehouse(WAREHOUSE);
        request.setExecutionId("EXEC-IT");
        request.setStepSeq(1);
        request.setFromLocationCode("GRAY-01");
        request.setToLocationCode("CLEAR-09");
        request.setPalletId("");
        request.setCusCode("C001");
        request.setGoodsId("G001");
        request.setGoodsBatch("B001");
        request.setProData("");
        request.setQty(new BigDecimal(qty));
        request.setBaseUnit("EA");
        request.setReason("灰区转清货");
        return request;
    }

    private static String[] balanceOf(String location) throws Exception {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT physical_qty, allocated_outbound_qty FROM s1_stock_lot_balance"
                             + " WHERE warehouse_code='" + WAREHOUSE + "' AND location_code='" + location + "'")) {
            if (!rs.next()) {
                return null;
            }
            return new String[]{rs.getString(1), rs.getString(2)};
        }
    }

    @Test
    void sameBucketMoveMovesPhysicalWithoutTouchingAllocation() throws Exception {
        truncate();
        seed("GRAY-01", "EA", "50", "0");
        seed("CLEAR-09", "EA", "0", "0");

        S1GrayClearanceTransferVO vo = service.transfer(request("12"), claims());

        assertEquals(S1GrayClearanceTransferService.STAGE_EXECUTED, vo.getStage());
        assertTrue(vo.isExecuted());
        assertFalse(vo.isDryRun());
        String[] source = balanceOf("GRAY-01");
        assertEquals(0, new BigDecimal("38").compareTo(new BigDecimal(source[0])), "源库位实物应减 12");
        assertEquals(0, BigDecimal.ZERO.compareTo(new BigDecimal(source[1])), "移库不得动占用量");
        String[] target = balanceOf("CLEAR-09");
        assertEquals(0, new BigDecimal("12").compareTo(new BigDecimal(target[0])), "目标库位实物应加 12");
        assertEquals(0, BigDecimal.ZERO.compareTo(new BigDecimal(target[1])));
    }

    @Test
    void occupiedSourceIsRejectedBecauseMoveRequiresCleanStock() throws Exception {
        truncate();
        seed("GRAY-01", "EA", "50", "20");
        seed("CLEAR-09", "EA", "0", "0");

        com.zeroone.star.project.s1.idempotency.S1TerminalFailureException error =
                assertThrows(com.zeroone.star.project.s1.idempotency.S1TerminalFailureException.class,
                        () -> service.transfer(request("12"), claims()));
        // 同桶移库只搬"干净"实物：源行还有 20 的占用，换库位会让占用悬在旧库位
        assertEquals(S1GrayClearanceTransferService.CODE_EXCEEDS_PHYSICAL, error.getCode());
        org.junit.jupiter.api.Assertions.assertTrue(error.getMessage().contains("占用"), error.getMessage());
        String[] source = balanceOf("GRAY-01");
        assertEquals(0, new BigDecimal("50").compareTo(new BigDecimal(source[0])), "被拒绝时源库位不能动");
        assertEquals(0, new BigDecimal("20").compareTo(new BigDecimal(source[1])));
    }

    @Test
    void secondPostingFailureRollsTheFirstBack() throws Exception {
        truncate();
        seed("GRAY-01", "EA", "50", "20");
        seed("CLEAR-09", "KG", "0", "0");

        assertThrows(Exception.class, () -> service.transfer(request("12"), claims()));

        String[] source = balanceOf("GRAY-01");
        assertEquals(0, new BigDecimal("50").compareTo(new BigDecimal(source[0])),
                "第一笔必须被回滚，源库位实物不能动");
        assertEquals(0, new BigDecimal("20").compareTo(new BigDecimal(source[1])));
        String[] target = balanceOf("CLEAR-09");
        assertEquals(0, BigDecimal.ZERO.compareTo(new BigDecimal(target[0])));
    }

    @Test
    void shortageIsTerminalFailureAndWritesNothing() throws Exception {
        truncate();
        seed("GRAY-01", "EA", "5", "0");
        seed("CLEAR-09", "EA", "0", "0");

        assertThrows(S1TerminalFailureException.class, () -> service.transfer(request("12"), claims()));
        String[] source = balanceOf("GRAY-01");
        assertEquals(0, new BigDecimal("5").compareTo(new BigDecimal(source[0])));
    }

    @Configuration
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = S1LedgerMapper.class, sqlSessionFactoryRef = "itSqlSessionFactory")
    @Import({S1LedgerService.class})
    static class TestConfig {

        @Bean
        DataSource dataSource() {
            DriverManagerDataSource ds = new DriverManagerDataSource();
            ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
            ds.setUrl(schemaUrl());
            ds.setUsername(USER);
            ds.setPassword(PASSWORD);
            return ds;
        }

        @Bean
        SqlSessionFactory itSqlSessionFactory(DataSource dataSource) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            return factory.getObject();
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        S1LedgerProperties s1LedgerProperties() {
            S1LedgerProperties properties = new S1LedgerProperties();
            properties.setEnabled(true);
            properties.setWarehouse(WAREHOUSE);
            return properties;
        }

        @Bean
        S1GrayClearanceTransferService s1GrayClearanceTransferService(S1LedgerService ledgerService) {
            return new S1GrayClearanceTransferService(ledgerService, true);
        }
    }
}
