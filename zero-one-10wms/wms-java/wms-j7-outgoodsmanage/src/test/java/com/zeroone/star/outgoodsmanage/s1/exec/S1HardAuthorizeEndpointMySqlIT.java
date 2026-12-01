package com.zeroone.star.outgoodsmanage.s1.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeroone.star.project.components.user.UserDTO;
import com.zeroone.star.project.components.user.UserHolder;
import com.zeroone.star.project.s1.authorize.S1ExecGrantProperties;
import com.zeroone.star.project.s1.authorize.S1ExecGrantReplayGuard;
import com.zeroone.star.project.s1.authorize.S1ExecGrantRequestScope;
import com.zeroone.star.project.s1.authorize.S1ExecGrantVerifier;
import com.zeroone.star.project.s1.authorize.S1HardAuthorize;
import com.zeroone.star.project.s1.authorize.S1HardAuthorizeAspect;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyCoordinator;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyGate;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyReplayException;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyRequestScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>
 * 描述：协议测试 1/2 的「HTTP 侧」真库集成验证。
 * </p>
 *
 * <p>
 * F-053 证明的是幂等账本本身（唯一键、行锁、回放、在途）。本类往上走一层，验证设计文档
 * §4.4 协议 1 的另一半语义：请求头里的 ExecGrant 票据经过真实切面验签后，与幂等门闩、
 * 业务写、缓存回放串起来的端到端形状——
 * <b>同键重放不重新执行、败者拿到与首次字节一致的回放体、锁等待超时是 409 不是 500</b>。
 * </p>
 *
 * <p>
 * <b>与生产的差别只在容器：</b>用一个只被切面调用的探针控制器代替真实 MVC 分发
 * （{@code RequestContextHolder} 里放 {@code MockHttpServletRequest}），
 * 票据、切面、验签器、门闩、事务管理器、业务表与迁移脚本全部是生产实现。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
class S1HardAuthorizeEndpointMySqlIT {

    private static final String IT_SCHEMA = "s1_hard_auth_it";
    private static final String HOST = System.getProperty("s1.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s1.it.port", "3306");
    private static final String USER = System.getProperty("s1.it.user", "root");
    private static final String PASSWORD = System.getProperty("s1.it.password", "123456");
    private static final String PARAMS =
            "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";
    private static final String SHORT_TIMEOUT_PARAMS =
            PARAMS + "&sessionVariables=innodb_lock_wait_timeout=1";

    /** Python 侧签发的真实固定向量（与 S1ExecGrantVerifierTest 同源）：exec=exec-1 / jti=jti-1 / W02。 */
    private static final String TOKEN =
            "eyJhbGciOiJIUzI1NiIsImtpZCI6InRlc3QtY3VycmVudCIsInR5cCI6IkpXVCJ9."
                    + "eyJhY3Rpb25fY29kZSI6IkNIRUNLX0JBVENIIiwiYXVkIjoid21zLXMxLWV4ZWMiLCJjdXNfY29kZXMiOlsiQzAwMSIsIkMwMDIiXSwiZW50aXR5X2lkcyI6WyJFMSIsIkUyIl0sImV4ZWN1dGlvbl9pZCI6ImV4ZWMtMSIsImV4cCI6MTcwMDAwMDA2MCwiaWF0IjoxNzAwMDAwMDAwLCJpc3MiOiJ3bXMtYWdlbnQtczEiLCJqdGkiOiJqdGktMSIsInRhcmdldF9zY29wZV9oYXNoIjoiNjIwZTRhZjY2NTA1YTA2ZWZlMjRmNDhhYTA1NDY5ZDhkYjQ2YjkwODc5NTQ5NDk2MzUzOTlkNjViZDdiMTM0YSIsIndhcmVob3VzZSI6IlcwMiJ9."
                    + "yRpgQ8G15mfOYwNsQX4-3aCoaKsIYU3atzEeCgv_4Fk";
    private static final String SECRET = "test-only-s1-exec-grant-secret-32-bytes";
    private static final Instant TOKEN_INSTANT = Instant.ofEpochSecond(1700000001);

    private static final String RECORD = "s1_idempotency_record";
    private static final String USED = "s1_exec_grant_used";
    private static final String DISPATCH = "s1_outsource_dispatch";

    private static boolean zoWmsHadRecordTableBefore;

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static AnnotationConfigApplicationContext context;
    private static ProbeController probe;
    private static UserHolder userHolder;

    // ---------------------------------------------------------------- 生命周期

    @BeforeAll
    static void setUpSchema() throws Exception {
        // 配置类字段用 @Value 注入，@Bean 方法里手写 setter 会被注入覆盖成空串；
        // 因此按它读取的键名置系统属性（@Value 的默认值是空串）。
        System.setProperty("S1_EXEC_GRANT_CURRENT_KID", "test-current");
        System.setProperty("S1_EXEC_GRANT_CURRENT_SECRET", SECRET);
        assumeTrue(canConnect(), "真实 MySQL 不可达（" + HOST + ":" + PORT + "），本类跳过");
        zoWmsHadRecordTableBefore = zoWmsHasTable(RECORD);
        rebuildSchema();
    }

    @AfterAll
    static void tearDownSchema() throws Exception {
        if (!Boolean.getBoolean("s1.it.keepSchema")) {
            dropSchema();
        }
        assertEquals(zoWmsHadRecordTableBefore, zoWmsHasTable(RECORD),
                "集成测试不应在 zo_wms 里创建 " + RECORD);
    }

    @BeforeEach
    void setUpContext() throws Exception {
        jdbc = new JdbcTemplate(newDataSource(PARAMS));
        jdbc.execute("TRUNCATE TABLE " + RECORD);
        jdbc.execute("TRUNCATE TABLE " + USED);
        jdbc.execute("TRUNCATE TABLE " + DISPATCH);

        userHolder = mock(UserHolder.class);
        UserDTO operator = human("u-1", "ckjl");
        when(userHolder.getCurrentUser()).thenReturn(operator);

        startContext(newDataSource(PARAMS));
    }

    /** 用指定数据源重建容器：锁等待用例需要把「短超时」的数据源装进切面的事务管理器。 */
    private static void startContext(DriverManagerDataSource ds) {
        if (context != null) {
            context.close();
        }
        context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("userHolder", userHolder);
        context.getBeanFactory().registerSingleton("dataSource", ds);
        context.register(TestConfig.class);
        context.refresh();
        probe = context.getBean(ProbeController.class);
    }

    @AfterEach
    void tearDownContext() {
        RequestContextHolder.resetRequestAttributes();
        if (context != null) {
            context.close();
        }
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("票据合法：走通切面 → 门闩 → 业务写，账本记 exec-1:1 且状态为待回写响应")
    void firstCallWritesOnce() throws Exception {
        Map<String, Object> result = probe.dispatch(new ProbeRequest("OSD-HTTP-1"));

        assertNotNull(result);
        assertEquals(1, count(DISPATCH), "业务表应只有 1 行");
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT idempotency_key, service_name, endpoint, actor_id, status FROM " + RECORD);
        assertEquals("exec-1:1", row.get("idempotency_key"), "幂等键应由服务端拼装，不接受调用方自报");
        assertEquals("j7", row.get("service_name"));
        assertEquals("POST /outbound/s1/outsource-dispatch", row.get("endpoint"));
        assertEquals("u-1", row.get("actor_id"));
        assertEquals("SUCCEEDED", row.get("status"), "完成后账本状态由 SUCCEEDED 表示，回放读的是 response_json");
        assertEquals(1, count(USED), "jti 应被消费一次");
    }

    @Test
    @DisplayName("同键重放：不执行业务、不重复消费 jti，回放体与首次字节一致")
    void replayReturnsIdenticalJson() throws Exception {
        Map<String, Object> first = probe.dispatch(new ProbeRequest("OSD-HTTP-1"));
        String expected = new ObjectMapper().writeValueAsString(first);

        S1IdempotencyReplayException replay =
                assertThrows(S1IdempotencyReplayException.class, () -> probe.dispatch(new ProbeRequest("OSD-HTTP-1")));

        assertEquals(expected, replay.getCachedResponseJson());
        assertEquals(1, count(DISPATCH), "回放不得再写业务表");
        assertEquals(1, count(USED), "回放不得再消费 jti（否则第二次调用会变 403）");
    }

    @Test
    @DisplayName("并发同键：一个执行一个回放，业务只写一次")
    void concurrentSameKeyWritesOnce() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<String>> tasks = Arrays.asList(
                    () -> race(barrier, "OSD-HTTP-C1"),
                    () -> race(barrier, "OSD-HTTP-C1"));
            List<Future<String>> futures = pool.invokeAll(tasks, 30, TimeUnit.SECONDS);
            List<String> outcomes = new ArrayList<>();
            for (Future<String> future : futures) {
                outcomes.add(future.get());
            }
            assertEquals(1, Collections.frequency(outcomes, "EXECUTED"), "应只有一个线程执行：" + outcomes);
            assertEquals(1, Collections.frequency(outcomes, "REPLAYED"), "另一个必须回放：" + outcomes);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, count(DISPATCH));
    }

    @Test
    @DisplayName("持锁未提交时同键请求等锁超时，映射为 409 而不是 500")
    void lockTimeoutIsConflict() throws Exception {
        DriverManagerDataSource shortDs = newDataSource(SHORT_TIMEOUT_PARAMS);
        startContext(shortDs);
        Connection holder = shortDs.getConnection();
        try {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.executeUpdate("INSERT INTO " + RECORD
                        + " (idempotency_key, service_name, endpoint, actor_id, request_hash, status)"
                        + " VALUES ('exec-1:1', 'j7', 'POST /x', 'u-1', 'hash', 'PENDING')");
            }
            S1IdempotencyException ex = assertThrows(S1IdempotencyException.class,
                    () -> probe.dispatch(new ProbeRequest("OSD-HTTP-L")));
            assertEquals("IDEMPOTENCY_LOCK_TIMEOUT", ex.getCode());
            assertEquals(409, ex.getStatus(), "锁等待超时必须能重试（409），不能是 500");
        } finally {
            holder.rollback();
            holder.close();
        }
        assertEquals(0, count(DISPATCH), "超时请求不得落业务行");
    }

    @Test
    @DisplayName("缺少 ExecGrant 票据：403，且不碰业务表与账本")
    void missingGrantIsForbidden() {
        install("OSD-HTTP-N", false);

        assertThrows(S1ExecGrantException.class, () -> probe.dispatch(new ProbeRequest("OSD-HTTP-N", false)));
        assertEquals(0, count(DISPATCH));
        assertEquals(0, count(RECORD));
    }

    @Test
    @DisplayName("角色不足：403，且票据不被消费")
    void wrongRoleIsForbidden() throws Exception {
        UserDTO stranger = human("u-9", "s1_ldr");
        when(userHolder.getCurrentUser()).thenReturn(stranger);

        assertThrows(S1AuthorizationException.class, () -> probe.dispatch(new ProbeRequest("OSD-HTTP-R")));
        assertEquals(0, count(DISPATCH));
        assertEquals(0, count(USED), "鉴权失败不得消费 jti");
    }

    // ---------------------------------------------------------------- 探针与装配

    private String race(CyclicBarrier barrier, String dispatchId) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        try {
            probe.dispatch(new ProbeRequest(dispatchId));
            return "EXECUTED";
        } catch (S1IdempotencyReplayException replay) {
            return "REPLAYED";
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static MockHttpServletRequest install(String dispatchId, boolean withGrant) {
        MockHttpServletRequest http = new MockHttpServletRequest("POST", "/outbound/s1/outsource-dispatch");
        if (withGrant) {
            http.addHeader("X-S1-Exec-Grant", TOKEN);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(http));
        return http;
    }

    private static UserDTO human(String id, String role) {
        UserDTO dto = mock(UserDTO.class);
        when(dto.getId()).thenReturn(id);
        when(dto.getUsername()).thenReturn(id);
        when(dto.getRoles()).thenReturn(Collections.singletonList(role));
        return dto;
    }

    static class ProbeRequest implements S1ExecGrantRequestScope, S1IdempotencyRequestScope {
        private final String dispatchId;

        ProbeRequest(String dispatchId) {
            this(dispatchId, true);
        }

        ProbeRequest(String dispatchId, boolean withGrant) {
            this.dispatchId = dispatchId;
            install(dispatchId, withGrant);
        }

        @Override
        public String getWarehouse() {
            return "W02";
        }

        @Override
        public List<String> getCusCodes() {
            return Arrays.asList("C001", "C002");
        }

        @Override
        public List<String> getEntityIds() {
            return Arrays.asList("E1", "E2");
        }

        String getDispatchId() {
            return dispatchId;
        }

        @Override
        public int idempotencyStepSeq() {
            return 1;
        }

        @Override
        public Map<String, Object> idempotencyScope() {
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("warehouse", getWarehouse());
            scope.put("dispatchId", dispatchId);
            return scope;
        }
    }

    /** 只被切面调用的探针：注解与生产端点同形，方法体只做一次业务写。 */
    static class ProbeController {
        private final DataSource dataSource;

        ProbeController(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        @S1HardAuthorize(roles = {"ckjl"}, requireExecGrant = true,
                execGrantAction = "CHECK_BATCH", idempotencyServiceName = "j7")
        public Map<String, Object> dispatch(ProbeRequest request) {
            String dispatchId = request.getDispatchId();
            new JdbcTemplate(dataSource).update(
                    "INSERT INTO " + DISPATCH + " (dispatch_id, execution_id, warehouse_code, wave_id,"
                            + " headcount, duration_hours, unit_price, estimated_cost, status, created_by)"
                            + " VALUES (?, 'exec-1', 'W02', 'W-1', 3, 2.00, 10.00, 60.00, 'DISPATCHED', 'u-1')",
                    dispatchId);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("dispatchId", dispatchId);
            result.put("executed", true);
            return result;
        }
    }

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class TestConfig {

        @Bean
        public S1ExecGrantProperties execGrantProperties() {
            S1ExecGrantProperties properties = new S1ExecGrantProperties();
            properties.setCurrentKid("test-current");
            properties.setCurrentSecret(SECRET);
            return properties;
        }

        @Bean
        public S1ExecGrantVerifier execGrantVerifier(S1ExecGrantProperties properties) {
            return new S1ExecGrantVerifier(properties, Clock.fixed(TOKEN_INSTANT, ZoneOffset.UTC));
        }

        @Bean
        public S1ExecGrantReplayGuard execGrantReplayGuard(DataSource dataSource) {
            return new S1ExecGrantReplayGuard(dataSource);
        }

        @Bean
        public S1IdempotencyGate idempotencyGate(DataSource dataSource) {
            return new S1IdempotencyGate(dataSource);
        }

        @Bean
        public S1IdempotencyCoordinator idempotencyCoordinator(S1IdempotencyGate gate) {
            return new S1IdempotencyCoordinator(gate);
        }

        @Bean
        public PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        public S1HardAuthorizeAspect s1HardAuthorizeAspect() {
            return new S1HardAuthorizeAspect();
        }

        @Bean
        public ProbeController probeController(DataSource dataSource) {
            return new ProbeController(dataSource);
        }
    }

    // ---------------------------------------------------------------- 库与迁移

    private static DriverManagerDataSource newDataSource(String params) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
        ds.setUrl("jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + params);
        ds.setUsername(USER);
        ds.setPassword(PASSWORD);
        return ds;
    }

    private static void rebuildSchema() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&serverTimezone=Asia/Shanghai&connectTimeout=5000", USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            statement.execute("CREATE DATABASE " + IT_SCHEMA + " DEFAULT CHARACTER SET utf8mb4");
        }
        dataSource = newDataSource(PARAMS);
        jdbc = new JdbcTemplate(dataSource);
        for (String sql : migrationStatements()) {
            jdbc.execute(sql);
        }
    }

    private static void dropSchema() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&serverTimezone=Asia/Shanghai&connectTimeout=5000", USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        }
    }

    private static List<String> migrationStatements() throws Exception {
        List<String> statements = new ArrayList<>();
        List<String> files = Arrays.asList("migrate_s1_m3_exec_safety.sql", "migrate_s1_exec_grant_used.sql");
        StringBuilder current = new StringBuilder();
        StringBuilder text = new StringBuilder();
        for (String file : files) {
            Path path = Paths.get("..", "..", "documents", "02、项目需求", "数据库", file);
            text.append(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).append("\n");
        }
        for (String line : text.toString().split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty() || trimmed.toUpperCase().startsWith("USE ")) {
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                statements.add(current.toString().trim());
                current.setLength(0);
            }
        }
        assumeTrue(statements.size() >= 6, "两个迁移文件应至少 6 条语句，实际 " + statements.size());
        return statements;
    }

    private static boolean canConnect() {
        try (Connection ignored = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&connectTimeout=3000", USER, PASSWORD)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean zoWmsHasTable(String table) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + HOST + ":" + PORT + "/?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&connectTimeout=3000", USER, PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT COUNT(*) FROM information_schema.TABLES"
                             + " WHERE TABLE_SCHEMA='zo_wms' AND TABLE_NAME='" + table + "'")) {
            rs.next();
            return rs.getInt(1) > 0;
        }
    }

    private int count(String table) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }
}
