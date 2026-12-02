package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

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

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * <p>把 outbox 状态机、真实发信翻译层（{@link S1HttpNoticeSender}）和真库连起来跑一遍。</p>
 *
 * <p>为什么需要这一层：{@code S1OutboxServiceTest} 用假 sender 验状态迁移，{@code S1HttpNoticeSenderTest}
 * 用假 client 验翻译，两边都绿**并不能推出"插一行 PENDING 会被真的送出去"**——中间还差
 * 「worker 抢行 → 调翻译层 → 按四分类写回」。本用例补的就是这一段，且不依赖任何真实 provider：
 * 只把 HTTP 客户端换成脚本化的假实现。</p>
 */
class S1OutboxSendIT {

    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");

    private static final int PORT = Integer.parseInt(System.getProperty("s1.it.port", "3306"));

    private static final String USER = System.getProperty("s1.it.user", "root");

    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");

    private static final String SCHEMA = "s1_outbox_send_it";

    /** surefire 的工作目录是模块目录（wms-java/wms-j2-msgmw），仓库根在上两级。 */
    private static final Path MIGRATION = Paths.get("..", "..", "documents", "02、项目需求", "数据库",
            "migrate_s1_m3_exec_safety.sql");

    private static AnnotationConfigApplicationContext context;

    private static S1OutboxMapper mapper;

    private static JdbcTemplate jdbc;

    private static S1OutboxProperties outboxProperties;

    private static S1NoticeSenderProperties senderProperties;

    private static ScriptedClient client;

    private static S1OutboxWorker worker;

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
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));

        outboxProperties = new S1OutboxProperties();
        outboxProperties.setBatchSize(10);
        outboxProperties.setLeaseSeconds(60);

        senderProperties = new S1NoticeSenderProperties();
        senderProperties.setMode("http");

        client = new ScriptedClient();
        S1OutboxService outboxService = new S1OutboxService(mapper, outboxProperties);
        S1NoticeSender sender = new S1HttpNoticeSender(client, senderProperties, new ObjectMapper());
        worker = new S1OutboxWorker(outboxService, sender, outboxProperties);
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
    void reset() {
        jdbc.execute("DELETE FROM s1_notice_outbox");
        client.reset();
    }

    @Test
    @DisplayName("PENDING 行经真实翻译层发出后落 SENT，并记住 provider 回执号")
    void pendingRowIsSentThroughTheRealTranslationLayer() {
        insertRow("O1", "IDEM-1", "DEDUPE-1", "{\"phone\":\"13800000000\",\"code\":\"A1\"}");
        client.receipt = new S1MessageClient.Receipt("BIZ-REQ", "BIZ-1");

        assertEquals(1, worker.runOnce());

        assertEquals(1, client.envelopes.size());
        assertEquals("13800000000", client.envelopes.get(0).getRecipient());
        assertEquals("A1", client.envelopes.get(0).getParams().get("code"));
        Map<String, Object> row = row("O1");
        assertEquals("SENT", row.get("status"));
        assertEquals("BIZ-1", row.get("provider_biz_id"));
        assertEquals(0, ((Number) row.get("retry_count")).intValue());
        assertNull(row.get("lease_owner"), "发完必须释放租约");
        assertNull(row.get("lease_until"), "发完必须释放租约");
    }

    @Test
    @DisplayName("对端暂时不可用时保持 PENDING 并推后重试，不是 DEAD")
    void retryableFailureKeepsRowPending() {
        insertRow("O1", "IDEM-1", "DEDUPE-1", "{\"phone\":\"13800000000\"}");
        client.failure = new S1MessageClient.Unavailable("503", null);

        assertEquals(1, worker.runOnce());

        Map<String, Object> row = row("O1");
        assertEquals("PENDING", row.get("status"));
        assertEquals(1, ((Number) row.get("retry_count")).intValue());
        LocalDateTime next = toLocalDateTime(row.get("next_retry_at"));
        assertNotNull(next);
        assertTrue(next.isAfter(LocalDateTime.now().minusMinutes(1)),
                "重试时间必须被推后，否则下一轮立刻又抢到同一行");
        assertNull(row.get("lease_owner"));
    }

    @Test
    @DisplayName("对端明确拒绝直接进 DEAD，凭证里带上拒绝原因")
    void permanentFailureMarksRowDead() {
        insertRow("O1", "IDEM-1", "DEDUPE-1", "{\"phone\":\"13800000000\"}");
        client.failure = new S1MessageClient.Rejected("400 手机号非法");

        assertEquals(1, worker.runOnce());

        Map<String, Object> row = row("O1");
        assertEquals("DEAD", row.get("status"));
        assertTrue(String.valueOf(row.get("manual_evidence")).contains("PROVIDER_REJECTED"),
                "DEAD 行必须留下可追溯的原因");
    }

    @Test
    @DisplayName("payload 里没有收件人时一次都不打对端，直接 DEAD")
    void missingRecipientNeverTouchesProvider() {
        insertRow("O1", "IDEM-1", "DEDUPE-1", "{\"code\":\"A1\"}");

        assertEquals(1, worker.runOnce());

        assertEquals(0, client.envelopes.size(), "没有收件人就不该调用发信通道");
        Map<String, Object> row = row("O1");
        assertEquals("DEAD", row.get("status"));
        assertTrue(String.valueOf(row.get("manual_evidence")).contains("RECIPIENT_MISSING"));
    }

    @Test
    @DisplayName("读超时这类不可判定结果进 MANUAL_CHECK，不许自动重发")
    void undeterminedOutcomeGoesToManualCheck() {
        insertRow("O1", "IDEM-1", "DEDUPE-1", "{\"phone\":\"13800000000\"}");
        client.failure = new S1MessageClient.Undetermined("read timeout", null);

        assertEquals(1, worker.runOnce());

        Map<String, Object> row = row("O1");
        assertEquals("MANUAL_CHECK", row.get("status"));
        assertTrue(String.valueOf(row.get("manual_evidence")).contains("PROVIDER_UNDETERMINED"));
        assertEquals(0, ((Number) row.get("retry_count")).intValue(), "人工裁决前不该累加重试次数");
    }

    private void insertRow(String outboxId, String idempotencyKey, String dedupeKey, String payloadJson) {
        jdbc.update("INSERT INTO s1_notice_outbox "
                        + "(outbox_id, idempotency_key, dedupe_window_key, execution_id, cus_code, channel,"
                        + " template_code, payload_json, status, retry_count) "
                        + "VALUES (?, ?, ?, 'EXEC-1', 'C001', 'SMS', 'TPL_ARRIVE', ?, 'PENDING', 0)",
                outboxId, idempotencyKey, dedupeKey, payloadJson);
    }

    /** MySQL 驱动可能把 DATETIME 映射成 LocalDateTime 或 Timestamp，两种都接住。 */
    private static LocalDateTime toLocalDateTime(Object value) {
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value instanceof Timestamp) {
            return ((Timestamp) value).toLocalDateTime();
        }
        if (value instanceof java.util.Date) {
            return new Timestamp(((java.util.Date) value).getTime()).toLocalDateTime();
        }
        return null;
    }

    private static Map<String, Object> row(String outboxId) {
        return jdbc.queryForMap("SELECT status, retry_count, next_retry_at, provider_biz_id,"
                + " manual_evidence, lease_owner, lease_until, fencing_token FROM s1_notice_outbox"
                + " WHERE outbox_id = ?", outboxId);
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

    /** 脚本化的发信通道：记录每次请求，按测试设定的方式失败。 */
    private static class ScriptedClient implements S1MessageClient {

        private final java.util.List<Envelope> envelopes = new java.util.ArrayList<>();

        private Receipt receipt = new Receipt("BIZ-REQ", "BIZ-1");

        private RuntimeException failure;

        @Override
        public Receipt send(Envelope envelope) {
            envelopes.add(envelope);
            if (failure != null) {
                throw failure;
            }
            return receipt;
        }

        void reset() {
            envelopes.clear();
            receipt = new Receipt("BIZ-REQ", "BIZ-1");
            failure = null;
        }
    }
}
