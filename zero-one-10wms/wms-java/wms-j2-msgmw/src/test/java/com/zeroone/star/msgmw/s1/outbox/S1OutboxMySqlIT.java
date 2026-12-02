package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Outbox 的真库测试（MySQL 8.0，临时 schema）。
 *
 * <p><b>不碰 {@code zo_wms}</b>：DDL 从仓库里的迁移件现读，{@code USE} 语句被剔除，
 * 任何含 {@code zo_wms} 的残留都会让启动直接失败。</p>
 *
 * <p>这里验的是"SQL 本身对不对"：SKIP LOCKED 的互斥、token 双条件 CAS、租约到期转人工、
 * 唯一键去重。Java 侧的分支判定在 {@code S1OutboxServiceTest} 里用 mock 覆盖。</p>
 */
class S1OutboxMySqlIT {

    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");

    private static final int PORT = Integer.parseInt(System.getProperty("s1.it.port", "3306"));

    private static final String USER = System.getProperty("s1.it.user", "root");

    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");

    private static final String SCHEMA = "s1_outbox_it";

    /** surefire 的工作目录是模块目录（wms-java/wms-j2-msgmw），仓库根在上两级。 */
    private static final Path MIGRATION = Paths.get("..", "..", "documents", "02、项目需求", "数据库",
            "migrate_s1_m3_exec_safety.sql");

    private static AnnotationConfigApplicationContext context;

    private static S1OutboxMapper mapper;

    private static JdbcTemplate jdbc;

    private static DataSource dataSource;

    @Configuration
    @MapperScan(basePackageClasses = S1OutboxMapper.class, sqlSessionFactoryRef = "itSqlSessionFactory")
    static class ItConfig {

        @Bean
        public DataSource itDataSource() {
            DriverManagerDataSource ds = new DriverManagerDataSource();
            ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
            ds.setUrl("jdbc:mysql://" + HOST + ":" + PORT + "/" + SCHEMA
                    + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false");
            ds.setUsername(USER);
            ds.setPassword(PASSWORD);
            return ds;
        }

        @Bean
        public SqlSessionFactory itSqlSessionFactory(DataSource itDataSource) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(itDataSource);
            return factory.getObject();
        }

        @Bean
        public DataSourceTransactionManager itTransactionManager(DataSource itDataSource) {
            return new DataSourceTransactionManager(itDataSource);
        }
    }

    @BeforeAll
    static void boot() throws Exception {
        runStatement("DROP DATABASE IF EXISTS `" + SCHEMA + "`");
        runStatement("CREATE DATABASE `" + SCHEMA + "` DEFAULT CHARACTER SET utf8mb4");
        runMigration();
        assertTemporarySchemaOnly("after-boot");

        context = new AnnotationConfigApplicationContext(ItConfig.class);
        mapper = context.getBean(S1OutboxMapper.class);
        dataSource = context.getBean(DataSource.class);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (context != null) {
            context.close();
        }
        runStatement("DROP DATABASE IF EXISTS `" + SCHEMA + "`");
        assertTemporarySchemaOnly("after-drop");
    }

    @BeforeEach
    void cleanTable() {
        jdbc.update("DELETE FROM s1_notice_outbox");
    }

    // ---------- 迁移本身 ----------

    @Test
    void migrationCreatesTheTableAndIsRerunnable() throws Exception {
        Integer tables = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = 's1_notice_outbox'",
                Integer.class, SCHEMA);
        assertEquals(1, tables);

        // 迁移件全部用 CREATE TABLE IF NOT EXISTS：第二遍必须不炸、不改结构。
        runMigration();
        Integer cols = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = ? AND table_name = 's1_notice_outbox'",
                Integer.class, SCHEMA);
        assertEquals(19, cols, "19 列（与设计文档 §3.1(3) 一致）");
    }

    @Test
    void newRowIsImmediatelyClaimable() {
        insertRow("O1", "IDEM-1", "C1:W1:TPL_ARRIVE:20261201");
        List<S1OutboxEntry> claimable = mapper.selectClaimable(10);
        assertEquals(1, claimable.size());
        assertEquals("O1", claimable.get(0).getOutboxId());
        assertNotNull(claimable.get(0).getNextRetryAt(), "next_retry_at 默认 NOW(3)，新行立即可被抢占");
    }

    // ---------- 抢占与 fencing ----------

    @Test
    void claimTurnsPendingIntoLeasedSending() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");

        int claimed = mapper.claim("O1", 0L, "owner-A", 60, 1L, "O1:f1");
        assertEquals(1, claimed);

        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.SENDING, row.getStatus());
        assertEquals("owner-A", row.getLeaseOwner());
        assertNotNull(row.getLeaseUntil());
        assertTrue(row.getLeaseUntil().isAfter(LocalDateTime.now().minusSeconds(1)));
        assertEquals(1L, row.getFencingToken());
        assertEquals("O1:f1", row.getProviderReqId());
    }

    @Test
    void staleTokenCannotClaimTheSameRowTwice() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        assertEquals(1, mapper.claim("O1", 0L, "owner-A", 60, 1L, "O1:f1"));

        // 第二个 worker 手上还是 token=0 的旧快照：CAS 必须拒绝。
        assertEquals(0, mapper.claim("O1", 0L, "owner-B", 60, 2L, "O1:f2"));
        assertEquals("owner-A", mapper.selectById("O1").getLeaseOwner());
    }

    @Test
    void skipLockedLetsASecondWorkerWalkPastALockedRow() throws Exception {
        insertRow("O1", "IDEM-1", "DEDUPE-1");

        try (Connection holder = connect()) {
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT outbox_id FROM s1_notice_outbox WHERE status='PENDING' ORDER BY created_at, outbox_id LIMIT 10 FOR UPDATE SKIP LOCKED")) {
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "持有锁的 worker 应能选中这一行");
                    assertEquals("O1", rs.getString(1));
                }
            }
            // 另一个连接（另一次 mapper 调用走新连接）此时必须"跳过"这一行而不是排队等待。
            List<S1OutboxEntry> other = mapper.selectClaimable(10);
            assertTrue(other.isEmpty(), "SKIP LOCKED 应让第二个 worker 立刻返回空集，而不是阻塞");

            holder.commit();
            assertEquals(1, mapper.selectClaimable(10).size(), "锁释放后该行重新可见");
        }
    }

    // ---------- 写回 ----------

    @Test
    void markSentRequiresTheCurrentFence() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        mapper.claim("O1", 0L, "owner-A", 60, 1L, "O1:f1");

        assertEquals(0, mapper.markSent("O1", 0L, "BIZ-X"), "过期 token 不得把行推进到 SENT");
        assertEquals(S1OutboxStatus.SENDING, mapper.selectById("O1").getStatus());

        assertEquals(1, mapper.markSent("O1", 1L, "BIZ-X"));
        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.SENT, row.getStatus());
        assertEquals("BIZ-X", row.getProviderBizId());
    }

    @Test
    void rescheduleWritesAttemptAndNextTime() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        mapper.claim("O1", 0L, "owner-A", 60, 1L, "O1:f1");

        LocalDateTime next = LocalDateTime.now().plusSeconds(60);
        assertEquals(1, mapper.reschedule("O1", 1L, 2, next));

        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.PENDING, row.getStatus());
        assertEquals(2, row.getRetryCount());
        assertNull(row.getLeaseOwner(), "重排后必须清租约，否则别人抢不走");
        assertNull(row.getLeaseUntil());
    }

    @Test
    void expiredLeaseBecomesManualCheckAndIsNeverRetried() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        // 负租约：模拟 worker 发信途中进程被杀，租约立刻过期。
        assertEquals(1, mapper.claim("O1", 0L, "dead-worker", -5, 1L, "O1:f1"));

        assertEquals(1, mapper.sweepExpiredLeases());

        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.MANUAL_CHECK, row.getStatus());
        assertTrue(row.getManualEvidence().startsWith("LEASE_EXPIRED:O1:f1:dead-worker"),
                "证据里要能看出是哪次租约、谁持有的：实际 " + row.getManualEvidence());
    }

    @Test
    void liveLeaseIsNotSwept() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        mapper.claim("O1", 0L, "owner-A", 60, 1L, "O1:f1");
        assertEquals(0, mapper.sweepExpiredLeases());
        assertEquals(S1OutboxStatus.SENDING, mapper.selectById("O1").getStatus());
    }

    // ---------- 取消与人工裁决 ----------

    @Test
    void cancelOnlyAffectsPendingRows() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        assertEquals(1, mapper.cancel("O1"));
        assertEquals(S1OutboxStatus.CANCELLED, mapper.selectById("O1").getStatus());

        insertRow("O2", "IDEM-2", "DEDUPE-2");
        mapper.claim("O2", 0L, "owner-A", 60, 1L, "O2:f1");
        assertEquals(0, mapper.cancel("O2"), "已经在发的行不能取消");
    }

    @Test
    void retryOnceRequiresManualCheckAndCurrentFence() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        // 负租约 → 立刻过期，sweep 才能把它转成 MANUAL_CHECK。
        mapper.claim("O1", 0L, "owner-A", -5, 1L, "O1:f1");
        assertEquals(1, mapper.sweepExpiredLeases());
        assertEquals(S1OutboxStatus.MANUAL_CHECK, mapper.selectById("O1").getStatus());

        assertEquals(0, mapper.resolveRetryOnce("O1", 0L, 2L, "O1:f2", "RETRY_ONCE；operator=u1"),
                "token 对不上不能裁决");
        assertEquals(1, mapper.resolveRetryOnce("O1", 1L, 2L, "O1:f2", "RETRY_ONCE；operator=u1"));

        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.PENDING, row.getStatus());
        assertEquals(2L, row.getFencingToken());
        assertEquals("O1:f2", row.getProviderReqId());
        assertEquals(0, row.getRetryCount(), "人工放行后重新计数");
        assertNull(row.getLeaseOwner());
    }

    @Test
    void abandonRequiresManualCheck() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        assertEquals(0, mapper.resolveAbandon("O1", "ABANDON；operator=u1"), "PENDING 不该被直接放弃");
        mapper.claim("O1", 0L, "owner-A", -5, 1L, "O1:f1");
        assertEquals(1, mapper.sweepExpiredLeases());

        assertEquals(1, mapper.resolveAbandon("O1", "ABANDON；operator=u1"));
        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.DEAD, row.getStatus());
        assertTrue(row.getManualEvidence().contains("ABANDON"));
    }

    // ---------- 唯一键 ----------

    @Test
    void duplicateIdempotencyKeyIsRejected() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        assertDuplicateKey("IDEM-1", () -> insertRow("O2", "IDEM-1", "DEDUPE-2"));
    }

    @Test
    void duplicateDedupeWindowIsRejected() {
        insertRow("O1", "IDEM-1", "C1:W1:TPL_ARRIVE:20261201");
        assertDuplicateKey("C1:W1:TPL_ARRIVE:20261201",
                () -> insertRow("O2", "IDEM-2", "C1:W1:TPL_ARRIVE:20261201"));
    }

    /** Spring 把 1062 翻成 DuplicateKeyException；真正要证的是底层错误码与撞的键。 */
    private static void assertDuplicateKey(String duplicateValue, org.junit.jupiter.api.function.Executable action) {
        RuntimeException ex = assertThrows(RuntimeException.class, action);
        Throwable cause = ex;
        Integer code = null;
        while (cause != null) {
            if (cause instanceof SQLException) {
                code = ((SQLException) cause).getErrorCode();
                break;
            }
            cause = cause.getCause();
        }
        assertEquals(1062, code, "唯一键必须挡住重复值：" + duplicateValue);
    }

    // ---------- helpers ----------

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + SCHEMA
                        + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false",
                USER, PASSWORD);
    }

    private void insertRow(String outboxId, String idempotencyKey, String dedupeKey) {
        jdbc.update("INSERT INTO s1_notice_outbox "
                        + "(outbox_id, idempotency_key, dedupe_window_key, execution_id, cus_code, channel,"
                        + " template_code, payload_json, status, retry_count) "
                        + "VALUES (?, ?, ?, 'EXEC-1', 'C001', 'SMS', 'TPL_ARRIVE', '{}', 'PENDING', 0)",
                outboxId, idempotencyKey, dedupeKey);
    }

    private static void runMigration() throws Exception {
        String sql = new String(Files.readAllBytes(MIGRATION), StandardCharsets.UTF_8);
        if (!sql.contains("s1_notice_outbox")) {
            throw new IllegalStateException("迁移件里没有 s1_notice_outbox，路径不对？" + MIGRATION.toAbsolutePath());
        }
        String stripped = stripComments(sql).replace("USE `zo_wms`;", "");
        if (stripped.contains("zo_wms")) {
            throw new IllegalStateException("迁移件仍引用 zo_wms，拒绝在共享库上执行");
        }
        // 所有语句同一条连接、默认库就是临时 schema：迁移件里的 USE 已被剔除，不能靠它切库。
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/" + SCHEMA
                        + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false",
                USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            for (String part : stripped.split(";")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    statement.execute(trimmed);
                }
            }
        }
    }

    private static String stripComments(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static void runStatement(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/?useUnicode=true&characterEncoding=utf8"
                        + "&serverTimezone=Asia/Shanghai&useSSL=false&allowMultiQueries=true",
                USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * 这条断言原来查的是「zo_wms 里不应出现 s1_notice_outbox」——它成立的前提是
     * "没有人对共享库跑过迁移件"。F-093 在 dev 上执行了 migrate_s1_m3_exec_safety.sql，
     * 这个前提已经破了：zo_wms 里合法地存在该表。继续用"有没有这张表"当替身，
     * 只会让本用例在正确的环境里失败。
     *
     * <p>现在守的是两件真正重要的事：临时 schema 不是 zo_wms；迁移件确实只落在临时 schema 上。</p>
     */
    private static void assertTemporarySchemaOnly(String stage) throws SQLException {
        if ("zo_wms".equals(SCHEMA)) {
            throw new IllegalStateException(stage + "：临时 schema 不能是共享库 zo_wms");
        }
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/information_schema?useSSL=false",
                USER, PASSWORD);
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT COUNT(*) FROM tables WHERE table_schema = ? AND table_name = 's1_notice_outbox'")) {
            ps.setString(1, SCHEMA);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                int expected = "after-boot".equals(stage) ? 1 : 0;
                assertEquals(expected, rs.getInt(1),
                        stage + "：临时 schema " + SCHEMA + " 的 s1_notice_outbox 数量不对");
            }
        }
    }
}
