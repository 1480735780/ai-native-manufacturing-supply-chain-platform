package com.zeroone.star.outgoodsmanage.s1.exec;

import com.zeroone.star.outgoodsmanage.s1.mapper.S1OutsourceDispatchMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：M3 外包派工台账 · 真实 MySQL 集成验证（F-052）。
 * </p>
 *
 * <p>
 * 单测证明不了的三件事，全在这里：
 * </p>
 * <ul>
 *     <li>{@code migrate_s1_m3_exec_safety.sql} 里新加的第 4 张表在真 MySQL 上确实能建
 *         （文件是既有的，加表时最容易出的错是列长度对不上、注释里的引号没闭合）；</li>
 *     <li>{@code uk_outsource_exec(execution_id)} 真的在<b>数据库层</b>挡住重复派工，
 *         而不是靠应用层判重——这条唯一键就是设计文档里「一次执行只能派一次工」的落点；</li>
 *     <li>{@code cancel} 的状态条件更新在真库上确实只影响 DISPATCHED 行，
 *         已撤销/已完成都影响 0 行，服务层的三条分支才有依据。</li>
 * </ul>
 *
 * <p>
 * 迁移文件里另外三张表（幂等/失败账本/事件 Outbox）也一并建，因为文件里把它们当同一批
 * M3 安全件交付；但本类只断言第 4 张表的行为，其余表建成功即可（它们的行为归属
 * F-049/F-050 的证据）。
 * </p>
 *
 * <p>临时 schema 用完即 DROP，并断言开发库 {@code zo_wms} 里没有因此多出这张表。</p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("M3 外包派工台账 · 真实 MySQL 集成验证")
class S1OutsourceCallMySqlIT {

    private static final String IT_SCHEMA = "s1_m3_outsource_it";
    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s1.it.port", "3306");
    private static final String USER = System.getProperty("s1.it.user", "root");
    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private static final String TABLE = "s1_outsource_dispatch";

    private static AnnotationConfigApplicationContext context;
    private static S1OutsourceDispatchMapper mapper;
    private static JdbcTemplate jdbc;
    private static boolean zoWmsHadTableBefore;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsHadTableBefore = zoWmsHasTable();
        rebuildSchema();

        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");

        context = new AnnotationConfigApplicationContext();
        context.registerBean("itDataSource", DataSource.class, () -> dataSource);
        context.register(ItConfig.class);
        context.refresh();

        mapper = context.getBean(S1OutsourceDispatchMapper.class);
        jdbc = new JdbcTemplate(dataSource);

        System.out.println("[IT] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，迁移语句数=" + migrationStatements().size());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (mapper != null) {
            System.out.println("[IT] 销毁前行数：" + countRows());
        }
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
        } else {
            dropSchema();
        }
        assertEquals(zoWmsHadTableBefore, zoWmsHasTable(),
                "集成测试不应在 zo_wms 里创建 " + TABLE);
    }

    @BeforeEach
    void truncate() {
        jdbc.execute("TRUNCATE TABLE " + TABLE);
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("迁移文件在真库建出四张表，第 4 张列齐且可插入")
    void migrationCreatesTable() {
        List<String> columns = jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?", String.class, IT_SCHEMA, TABLE);
        assertEquals(11, columns.size(), "s1_outsource_dispatch 应有 11 列：" + columns);
        assertTrue(columns.containsAll(java.util.Arrays.asList("dispatch_id", "execution_id",
                "warehouse_code", "wave_id", "headcount", "duration_hours", "unit_price",
                "estimated_cost", "status", "created_by", "created_at")), "列清单不符：" + columns);

        Integer uniq = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS"
                        + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND INDEX_NAME = 'uk_outsource_exec'",
                Integer.class, IT_SCHEMA, TABLE);
        assertEquals(1, uniq, "uk_outsource_exec 应存在");

        jdbc.execute("INSERT INTO " + TABLE + " (dispatch_id, execution_id, warehouse_code, wave_id,"
                + " headcount, duration_hours, unit_price, estimated_cost, created_by)"
                + " VALUES ('OSD-raw', 'EXE-raw', 'WH-01', 'WAVE-1', 2, 1.50, 10.00, 30.00, 'IT')");
        assertEquals(1, countRows());
    }

    @Test
    @DisplayName("mapper 插入后能按 dispatch_id 与 execution_id 各查回一行")
    void insertAndSelect() {
        mapper.insert(row("OSD-1", "EXE-1", "DISPATCHED"));

        S1OutsourceDispatchRow byId = mapper.selectByDispatchId("OSD-1");
        assertNotNull(byId);
        assertEquals("EXE-1", byId.getExecutionId());
        assertEquals("WH-01", byId.getWarehouseCode());
        assertEquals("WAVE-1", byId.getWaveId());
        assertEquals(Integer.valueOf(4), byId.getHeadcount());
        assertEquals(0, new BigDecimal("2.50").compareTo(byId.getDurationHours()));
        assertEquals(0, new BigDecimal("33.33").compareTo(byId.getUnitPrice()));
        assertEquals(0, new BigDecimal("333.30").compareTo(byId.getEstimatedCost()));
        assertEquals("DISPATCHED", byId.getStatus());
        assertEquals("SYSTEM_AUTO", byId.getCreatedBy());
        assertNotNull(byId.getCreatedAt(), "created_at 应有数据库默认值");

        S1OutsourceDispatchRow byExec = mapper.selectByExecutionId("EXE-1");
        assertNotNull(byExec);
        assertEquals("OSD-1", byExec.getDispatchId());

        assertNull(mapper.selectByDispatchId("OSD-none"));
        assertNull(mapper.selectByExecutionId("EXE-none"));
    }

    @Test
    @DisplayName("同一次执行重复派工被唯一键在数据库层拒绝")
    void duplicateExecutionIsRejectedByDatabase() {
        mapper.insert(row("OSD-1", "EXE-1", "DISPATCHED"));

        DuplicateKeyException e = assertThrows(DuplicateKeyException.class,
                () -> mapper.insert(row("OSD-2", "EXE-1", "DISPATCHED")));
        assertNotNull(e.getMessage());
        assertEquals(1, countRows(), "撞键后表里仍应只有一行");
    }

    @Test
    @DisplayName("cancel 只影响 DISPATCHED：第二次撤销影响 0 行")
    void cancelIsConditional() {
        mapper.insert(row("OSD-1", "EXE-1", "DISPATCHED"));

        assertEquals(1, mapper.cancel("OSD-1"));
        assertEquals("CANCELLED", mapper.selectByDispatchId("OSD-1").getStatus());

        assertEquals(0, mapper.cancel("OSD-1"), "已撤销的单再撤一次应影响 0 行");
    }

    @Test
    @DisplayName("cancel 不影响非 DISPATCHED 状态（例如已完成）")
    void cancelDoesNotTouchCompleted() {
        mapper.insert(row("OSD-1", "EXE-1", "COMPLETED"));

        assertEquals(0, mapper.cancel("OSD-1"));
        assertEquals("COMPLETED", mapper.selectByDispatchId("OSD-1").getStatus());
    }

    @Test
    @DisplayName("cancel 不存在的单据影响 0 行（不报错）")
    void cancelMissingReturnsZero() {
        assertEquals(0, mapper.cancel("OSD-missing"));
    }

    // ---------------------------------------------------------------- 辅助

    private static S1OutsourceDispatchRow row(String dispatchId, String executionId, String status) {
        S1OutsourceDispatchRow row = new S1OutsourceDispatchRow();
        row.setDispatchId(dispatchId);
        row.setExecutionId(executionId);
        row.setWarehouseCode("WH-01");
        row.setWaveId("WAVE-1");
        row.setHeadcount(4);
        row.setDurationHours(new BigDecimal("2.50"));
        row.setUnitPrice(new BigDecimal("33.33"));
        row.setEstimatedCost(new BigDecimal("333.30"));
        row.setStatus(status);
        row.setCreatedBy("SYSTEM_AUTO");
        return row;
    }

    private static int countRows() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE, Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * 读仓库里的真实迁移文件并按 {@code ;} 切句。
     * <p>{@code USE zo_wms} 被剔除：集成测试要落在临时 schema 上，不能碰开发库。</p>
     */
    private static List<String> migrationStatements() {
        Path file = ddlDirectory().resolve("migrate_s1_m3_exec_safety.sql");
        List<String> statements = new ArrayList<>();
        try {
            String raw = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            StringBuilder current = new StringBuilder();
            for (String line : raw.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                    continue;
                }
                current.append(line).append('\n');
                if (trimmed.endsWith(";")) {
                    String statement = current.toString().trim();
                    statement = statement.substring(0, statement.length() - 1).trim();
                    if (!statement.toUpperCase().startsWith("USE ")) {
                        statements.add(statement);
                    }
                    current.setLength(0);
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("读取迁移文件失败：" + file + "，" + ex.getMessage(), ex);
        }
        if (statements.isEmpty()) {
            throw new IllegalStateException("迁移文件里没切出任何语句：" + file);
        }
        return statements;
    }

    private static Path ddlDirectory() {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6 && current != null; i++) {
            Path candidate = current.resolve("documents").resolve("02、项目需求").resolve("数据库");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到 DDL 目录（documents/02、项目需求/数据库），user.dir="
                + System.getProperty("user.dir"));
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD)) {
            return true;
        } catch (Exception ex) {
            System.out.println("[IT] 连不上 " + HOST + ":" + PORT + "：" + ex.getMessage());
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
        }
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            for (String ddl : migrationStatements()) {
                st.execute(ddl);
            }
        }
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

    private static boolean zoWmsHasTable() {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.TABLES"
                     + " WHERE TABLE_SCHEMA = 'zo_wms' AND TABLE_NAME = '" + TABLE + "'")) {
            return rs.next() && rs.getInt(1) > 0;
        } catch (Exception ex) {
            System.out.println("[IT] 读取 zo_wms 表清单失败：" + ex.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------- Spring 装配

    @Configuration
    @EnableTransactionManagement
    @org.mybatis.spring.annotation.MapperScan(
            basePackageClasses = {S1OutsourceDispatchMapper.class},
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
    }
}
