package com.zeroone.star.outgoodsmanage.s1.whitelist;

import com.zeroone.star.outgoodsmanage.s1.mapper.S1OmStaWhitelistMapper;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <p>
 * 描述：出库单终态白名单 · 真实 MySQL 集成验证（F-047）。
 * </p>
 *
 * <p>
 * 验证单元测试证明不了的三件事：
 * </p>
 * <ul>
 *     <li>迁移脚本 {@code migrate_s1_md_om_sta_whitelist.sql} 在真 MySQL 上能建表并写入 7 行种子，
 *         且重复执行幂等（{@code INSERT IGNORE}）；</li>
 *     <li>mapper 的时间窗过滤用的是数据库时钟，{@code effective_to} 过期与
 *         {@code effective_from} 未来都真的不命中；</li>
 *     <li>表被 DROP（R6 未落地/误删）时判定器回退常量桶而不是抛异常给业务事务。</li>
 * </ul>
 *
 * <p>
 * 临时 schema 用完即 DROP，并且断言开发库 {@code zo_wms} 里没有多出白名单表
 * —— 集成测试绝不能把种子数据写进开发库。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author 阿伟
 * @since 2026-12-01
 */
@DisplayName("M2 出库单终态白名单 · 真实 MySQL 集成验证")
class S1OmStaWhitelistMySqlIT {

    private static final String IT_SCHEMA = "s1_om_sta_it";
    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s1.it.port", "3306");
    private static final String USER = System.getProperty("s1.it.user", "root");
    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private static final String WH = "IT-WH";
    private static final String OM_STA_REVIEWED = "复核完成";

    private static AnnotationConfigApplicationContext context;
    private static S1OmStaWhitelistResolver resolver;
    private static JdbcTemplate jdbc;
    private static boolean zoWmsHadTableBefore;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsHadTableBefore = zoWmsHasWhitelistTable();
        rebuildSchema();

        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS, USER, PASSWORD);
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");

        context = new AnnotationConfigApplicationContext();
        context.registerBean("itDataSource", DataSource.class, () -> dataSource);
        context.register(ItConfig.class);
        context.refresh();

        resolver = new S1OmStaWhitelistResolver(context.getBean(S1OmStaWhitelistMapper.class));
        jdbc = new JdbcTemplate(dataSource);

        System.out.println("[IT] MySQL " + serverVersion() + "，schema=" + IT_SCHEMA
                + "，种子行数=" + countRows());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        if (jdbc != null) {
            System.out.println("[IT] 销毁前行数：" + countRows());
        }
        if (Boolean.getBoolean("s1.it.keepSchema")) {
            System.out.println("[IT] -Ds1.it.keepSchema=true，保留 " + IT_SCHEMA + " 供人工查看，请记得手工 DROP");
        } else {
            dropSchema();
        }
        assertEquals(zoWmsHadTableBefore, zoWmsHasWhitelistTable(),
                "集成测试不应在 zo_wms 里创建 md_om_sta_whitelist");
    }

    /** 每个用例都回到"只有迁移种子"的干净状态。 */
    @BeforeEach
    void resetToSeed() {
        jdbc.execute("TRUNCATE TABLE md_om_sta_whitelist");
        for (String ddl : migrationStatements()) {
            if (ddl.trim().toUpperCase().startsWith("INSERT")) {
                jdbc.execute(ddl);
            }
        }
        assertEquals(7, countRows(), "迁移脚本应恰好写入 7 行种子");
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("迁移脚本建表 + 7 行种子，且可以重复执行")
    void migrationIsIdempotent() {
        // 再跑一遍完整脚本：CREATE TABLE IF NOT EXISTS + INSERT IGNORE 都不该报错，行数不变
        for (String ddl : migrationStatements()) {
            jdbc.execute(ddl);
        }
        assertEquals(7, countRows(), "重复执行迁移不应产生重复种子");

        Integer allow = jdbc.queryForObject(
                "SELECT COUNT(*) FROM md_om_sta_whitelist WHERE effect = 'DEDUCT_ALLOW'", Integer.class);
        Integer deny = jdbc.queryForObject(
                "SELECT COUNT(*) FROM md_om_sta_whitelist WHERE effect = 'DEDUCT_DENY'", Integer.class);
        assertEquals(1, allow, "允许行只应是「复核完成」一条");
        assertEquals(6, deny);
        assertEquals("base_goodscount", jdbc.queryForObject(
                "SELECT require_qty_src FROM md_om_sta_whitelist WHERE om_sta = ?", String.class, OM_STA_REVIEWED));
    }

    @Test
    @DisplayName("真实走表：为「已发运」新增 ALLOW 行后判定放行（证明不是常量兜底）")
    void tablePathIsUsed() {
        assertFalse(resolver.isAllowed(WH, "已发运"), "常量桶里没有「已发运」");
        insertRow("", "已发运", "DEDUCT_ALLOW", "base_goodscount", null, null);
        assertTrue(resolver.isAllowed(WH, "已发运"), "表里有 ALLOW 行就该放行");
    }

    @Test
    @DisplayName("effective_to 已过期：不再命中，且不会因为过期行仍占位而误判")
    void expiredRowIsIgnored() {
        String expired = "已发运";
        insertRow("", expired, "DEDUCT_ALLOW", "base_goodscount", null, null);
        assertTrue(resolver.isAllowed(WH, expired));
        jdbc.update("UPDATE md_om_sta_whitelist SET effective_to = DATE_SUB(NOW(3), INTERVAL 1 SECOND)"
                + " WHERE om_sta = ?", expired);
        assertFalse(resolver.isAllowed(WH, expired), "过期行不能命中");
    }

    @Test
    @DisplayName("effective_from 在未来：尚未生效")
    void futureRowIsIgnored() {
        String future = "已发运";
        insertRow("", future, "DEDUCT_ALLOW", "base_goodscount",
                "DATE_ADD(NOW(3), INTERVAL 1 DAY)", null);
        assertFalse(resolver.isAllowed(WH, future));
    }

    @Test
    @DisplayName("仓库专属 DENY 覆盖全局 ALLOW（真库判定）")
    void specificDenyBeatsGlobalAllow() {
        assertTrue(resolver.isAllowed(WH, OM_STA_REVIEWED), "全局种子行放行");
        insertRow(WH, OM_STA_REVIEWED, "DEDUCT_DENY", null, null, null);
        assertFalse(resolver.isAllowed(WH, OM_STA_REVIEWED), "专属 DENY 应覆盖全局 ALLOW");
        assertTrue(resolver.isAllowed("OTHER-WH", OM_STA_REVIEWED), "别的仓库不受影响");
    }

    @Test
    @DisplayName("作废类被错配成 ALLOW 也不扣减（硬拒绝在代码里，不随表走）")
    void hardDenySurvivesMisconfiguration() {
        jdbc.update("UPDATE md_om_sta_whitelist SET effect = 'DEDUCT_ALLOW',"
                + " require_qty_src = 'base_goodscount' WHERE om_sta = '已删除'");
        assertFalse(resolver.isAllowed(WH, "已删除"));
    }

    @Test
    @DisplayName("ALLOW 行缺 require_qty_src 时整行不生效")
    void allowWithoutQtySrcIsInert() {
        insertRow("", "已发运", "DEDUCT_ALLOW", "", null, null);
        assertFalse(resolver.isAllowed(WH, "已发运"));
    }

    @Test
    @DisplayName("表被 DROP：回退常量桶，不把异常抛给业务事务")
    void missingTableFallsBack() {
        jdbc.execute("DROP TABLE md_om_sta_whitelist");
        assertTrue(resolver.isAllowed(WH, OM_STA_REVIEWED), "缺表时铁定回退常量桶");
        assertFalse(resolver.isAllowed(WH, "已发运"));
        // 还原给后续用例（本类是最后一个跑的也无所谓，resetToSeed 会重建）
        for (String ddl : migrationStatements()) {
            if (ddl.trim().toUpperCase().startsWith("CREATE")) {
                jdbc.execute(ddl);
            }
        }
    }

    @Test
    @DisplayName("空表（表在但没数据）：同样回退常量桶，不静默全拒")
    void emptyTableFallsBack() {
        jdbc.execute("TRUNCATE TABLE md_om_sta_whitelist");
        assertEquals(0, countRows());
        assertTrue(resolver.isAllowed(WH, OM_STA_REVIEWED));
        assertFalse(resolver.isAllowed(WH, "已发运"));
    }

    // ---------------------------------------------------------------- 辅助

    private static void insertRow(String warehouse, String omSta, String effect, String qtySrc,
                                  String effectiveFromExpr, String effectiveToExpr) {
        StringBuilder sql = new StringBuilder("INSERT INTO md_om_sta_whitelist"
                + " (warehouse_code, om_sta, effect, require_qty_src, effective_from, effective_to) VALUES (?,?,?,?,");
        sql.append(effectiveFromExpr == null ? "NULL" : effectiveFromExpr);
        sql.append(',');
        sql.append(effectiveToExpr == null ? "NULL" : effectiveToExpr);
        sql.append(')');
        // require_qty_src 是 NOT NULL DEFAULT ''，显式传 null 会撞约束；null 语义是"留空"
        jdbc.update(sql.toString(), warehouse, omSta, effect, qtySrc == null ? "" : qtySrc);
    }

    private static int countRows() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM md_om_sta_whitelist", Integer.class);
        return count == null ? 0 : count;
    }

    /** 读仓库里的真实迁移脚本（唯一事实源），只把 USE 目标换成临时 schema。 */
    private static List<String> migrationStatementsCache;

    private static List<String> migrationStatements() {
        if (migrationStatementsCache != null) {
            return migrationStatementsCache;
        }
        Path file = findDbDir().resolve("migrate_s1_md_om_sta_whitelist.sql");
        StringBuilder sb = new StringBuilder();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                sb.append(line).append('\n');
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读不到迁移脚本 " + file, ex);
        }
        String ddl = sb.toString().replaceAll("(?i)USE\\s+`?zo_wms`?\\s*;", "");
        if (ddl.toLowerCase().contains("zo_wms")) {
            throw new IllegalStateException("迁移脚本仍指向 zo_wms，拒绝执行（防止污染开发库）");
        }
        List<String> statements = new ArrayList<>();
        for (String part : ddl.split(";")) {
            if (!part.trim().isEmpty()) {
                statements.add(part.trim());
            }
        }
        migrationStatementsCache = statements;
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

    /** 开发库里是否已有 md_om_sta_whitelist（用来证明集成测试没碰开发库）。 */
    private static boolean zoWmsHasWhitelistTable() {
        try (Connection conn = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.TABLES"
                     + " WHERE TABLE_SCHEMA = 'zo_wms' AND TABLE_NAME = 'md_om_sta_whitelist'")) {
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
            basePackageClasses = {S1OmStaWhitelistMapper.class},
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
