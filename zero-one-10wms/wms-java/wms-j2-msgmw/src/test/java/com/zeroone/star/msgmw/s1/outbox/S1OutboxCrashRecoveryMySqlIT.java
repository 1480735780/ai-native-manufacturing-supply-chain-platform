package com.zeroone.star.msgmw.s1.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.ArrayList;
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
 * 协议测试 4 的 Java 侧：Outbox 崩溃与人工恢复的整条链（真 MySQL 8.0，临时 schema）。
 *
 * <p>既有 {@code S1OutboxMySqlIT} 验的是单条 SQL、{@code S1OutboxWorkerTest} 验的是带 mock 的调用顺序。
 * 这里补的是两者都没有的：<b>把 worker、service、mapper 按生产顺序接起来，让一个 worker「崩溃」，
 * 再看另一个 worker 会不会替它盲发</b>。设计文档 §4.4 协议 4 要的正是这个语义——
 * 租约过期的行只能转 {@code MANUAL_CHECK} 交人，任何自动重试都是把「不知道发没发出去」变成「可能发了两遍」。</p>
 *
 * <p>崩溃是<b>真实模拟</b>的：用负租约秒数抢占，等于 worker 抢到行之后立刻失联。
 * 之后不修改任何状态，直接让第二个 worker 正常跑一轮。</p>
 */
class S1OutboxCrashRecoveryMySqlIT {

    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");

    private static final int PORT = Integer.parseInt(System.getProperty("s1.it.port", "3306"));

    private static final String USER = System.getProperty("s1.it.user", "root");

    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");

    private static final String SCHEMA = "s1_outbox_crash_it";

    /** surefire 的工作目录是模块目录（wms-java/wms-j2-msgmw），仓库根在上两级。 */
    private static final Path MIGRATION = Paths.get("..", "..", "documents", "02、项目需求", "数据库",
            "migrate_s1_m3_exec_safety.sql");

    private static AnnotationConfigApplicationContext context;

    private static S1OutboxMapper mapper;

    private static JdbcTemplate jdbc;

    private static S1OutboxProperties properties;

    private static S1OutboxService service;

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
        assertTemporarySchemaOnly("before-boot");
        runStatement("DROP DATABASE IF EXISTS `" + SCHEMA + "`");
        runStatement("CREATE DATABASE `" + SCHEMA + "` DEFAULT CHARACTER SET utf8mb4");
        runMigration();
        assertTemporarySchemaOnly("after-boot");

        context = new AnnotationConfigApplicationContext(ItConfig.class);
        mapper = context.getBean(S1OutboxMapper.class);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));

        properties = new S1OutboxProperties();
        properties.setEnabled(true);
        properties.setBatchSize(20);
        properties.setLeaseSeconds(60);
        service = new S1OutboxService(mapper, properties);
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

    // ---------- 协议 4：崩溃与人工恢复 ----------

    @Test
    void crashedWorkerRowIsNeverResentBeforeHumanDecision() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        List<S1OutboxEntry> claimed = service.claimBatch("owner-A", 20, -5);
        assertEquals(1, claimed.size(), "第一个 worker 应当抢到这一行");
        assertEquals("owner-A", claimed.get(0).getLeaseOwner());

        // worker A 在此刻崩溃：什么都没写回。第二个 worker 跑一轮。
        RecordingSender sender = new RecordingSender(S1NoticeSendResult.sent("BIZ-1"));
        S1OutboxWorker workerB = new S1OutboxWorker(service, sender, properties);
        int sent = workerB.runOnce();

        assertEquals(0, sent, "租约过期的行绝不能被这一轮当成待发");
        assertTrue(sender.sentIds.isEmpty(), "崩溃租约不得被盲发：实际发出了 " + sender.sentIds);

        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.MANUAL_CHECK, row.getStatus());
        assertTrue(row.getManualEvidence().startsWith("LEASE_EXPIRED:"), "证据要能看出是租约过期：" + row.getManualEvidence());
        assertTrue(row.getManualEvidence().contains("owner-A"), "证据要留下是谁丢的租约：" + row.getManualEvidence());
        assertNull(row.getLeaseOwner(), "转人工后必须清掉租约，否则还会被当成有人负责");
        assertNull(row.getLeaseUntil());
    }

    @Test
    void lateWriteBackFromCrashedWorkerCannotOverwriteManualCheck() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        S1OutboxEntry crashed = service.claimBatch("owner-A", 20, -5).get(0);
        mapper.sweepExpiredLeases();

        // worker A 其实没死透，醒来后拿旧 token 写回「已发送」。
        service.complete(crashed, S1NoticeSendResult.sent("BIZ-LATE"));

        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.MANUAL_CHECK, row.getStatus(), "旧 token 的写回不能覆盖人工待判状态");
        assertNull(row.getProviderBizId(), "迟到的成功回执也不能落库：那条通知是否真的发出去了还没人确认");
    }

    @Test
    void humanRetryOnceBumpsFenceAndRequeues() {
        String outboxId = crashIntoManualCheck();

        S1OutboxEntry resolved = service.resolveManual(outboxId, "RETRY_ONCE", "客户确认未收到", "s1_sup:u1");

        assertEquals(S1OutboxStatus.PENDING, resolved.getStatus());
        assertEquals(2L, resolved.getFencingToken(), "RETRY_ONCE 必须强制递增 fencing_token");
        assertEquals("O1:f2", resolved.getProviderReqId(), "新租约必须配新的 provider_req_id");
        assertEquals(0, resolved.getRetryCount(), "人工放行后重新计数");
        assertTrue(resolved.getManualEvidence().contains("operator=s1_sup:u1"), "裁决必须留痕");
        assertTrue(resolved.getManualEvidence().contains("客户确认未收到"));
    }

    @Test
    void retriedRowIsSentByAnotherWorkerWithTheNewFence() {
        String outboxId = crashIntoManualCheck();
        service.resolveManual(outboxId, "RETRY_ONCE", "客户确认未收到", "s1_sup:u1");

        RecordingSender sender = new RecordingSender(S1NoticeSendResult.sent("BIZ-2"));
        new S1OutboxWorker(service, sender, properties).runOnce();

        assertEquals(1, sender.sentIds.size(), "人工放行之后才允许再发一次");
        assertEquals("O1", sender.sentIds.get(0));
        S1OutboxEntry row = mapper.selectById(outboxId);
        assertEquals(S1OutboxStatus.SENT, row.getStatus());
        assertEquals("BIZ-2", row.getProviderBizId());
        assertEquals(3L, row.getFencingToken(), "抢占本身也递增栅栏号：RETRY_ONCE 置 2，抢占后为 3");
        assertNull(row.getLeaseOwner(), "发完必须释放租约");
    }

    @Test
    void abandonStopsTheChainAndWorkerNeverSendsIt() {
        String outboxId = crashIntoManualCheck();

        S1OutboxEntry resolved = service.resolveManual(outboxId, "ABANDON", "电话回访确认已收到", "s1_cs:u2");

        assertEquals(S1OutboxStatus.DEAD, resolved.getStatus());
        assertEquals(1L, resolved.getFencingToken(), "放弃不该改栅栏号");
        RecordingSender sender = new RecordingSender(S1NoticeSendResult.sent("BIZ-3"));
        new S1OutboxWorker(service, sender, properties).runOnce();
        assertTrue(sender.sentIds.isEmpty(), "已放弃的通知永不再发");
        assertEquals(S1OutboxStatus.DEAD, mapper.selectById(outboxId).getStatus());
    }

    @Test
    void resolutionRequiresManualCheckAndEvidence() {
        insertRow("O-PENDING", "IDEM-P", "DEDUPE-P");
        assertThrows(S1OutboxConflictException.class,
                () -> service.resolveManual("O-PENDING", "RETRY_ONCE", "还没轮到人工", "s1_sup:u1"),
                "PENDING 的行不能被人工裁决");

        String outboxId = crashIntoManualCheck();
        assertThrows(IllegalArgumentException.class,
                () -> service.resolveManual(outboxId, "RETRY_ONCE", "  ", "s1_sup:u1"),
                "没有凭证的裁决必须拒绝：说不出为什么，就等于没判");
        assertEquals(S1OutboxStatus.MANUAL_CHECK, mapper.selectById(outboxId).getStatus());

        assertThrows(IllegalArgumentException.class,
                () -> service.resolveManual(outboxId, "RESEND_FOREVER", "随便发", "s1_sup:u1"),
                "只接受 RETRY_ONCE / ABANDON");
    }

    // ---------- helpers ----------

    /** 造出一条「worker 抢到行后立刻失联」的 MANUAL_CHECK 记录，返回 outboxId。 */
    private String crashIntoManualCheck() {
        insertRow("O1", "IDEM-1", "DEDUPE-1");
        // 本轮可能还有别的 PENDING 行被一起抢占（同一 batch），这里只要求「O1 被抢到」。
        assertTrue(service.claimBatch("owner-A", 20, -5).size() >= 1);
        assertTrue(mapper.sweepExpiredLeases() >= 1, "至少 O1 的过期租约要被扫到");
        S1OutboxEntry row = mapper.selectById("O1");
        assertEquals(S1OutboxStatus.MANUAL_CHECK, row.getStatus(), "前置条件：必须已转人工");
        assertFalse(row.getManualEvidence().isEmpty());
        return "O1";
    }

    /** 记录被真正发出去的单号，用来证「没发」这件事。 */
    private static final class RecordingSender implements S1NoticeSender {

        private final S1NoticeSendResult result;

        private final List<String> sentIds = new ArrayList<>();

        RecordingSender(S1NoticeSendResult result) {
            this.result = result;
        }

        @Override
        public S1NoticeSendResult send(S1NoticeMessage message) {
            assertNotNull(message.getOutboxId(), "发信消息必须带单号");
            sentIds.add(message.getOutboxId());
            return result;
        }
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
     * 守的是"迁移件只落在临时 schema 上"，而不是"共享库里不该有这张表"。
     *
     * <p>原来的写法是断言 {@code zo_wms} 里不存在 {@code s1_notice_outbox}——它成立的前提是
     * 没人对共享库跑过迁移件。F-093 在 dev 上执行了迁移件，这个前提已经破了，
     * 于是本类会永久失败；而 {@code *IT} 当时不在门禁里，没人发现（F-105 补上 --s1-it 后才暴露）。</p>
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
