package com.zeroone.star.stockln.s2.accept;

import com.zeroone.star.project.s2.accept.AcceptanceRecordRepository;
import com.zeroone.star.project.s2.accept.AcceptanceRecordRow;
import com.zeroone.star.project.s2.accept.AcceptanceStateGate;
import com.zeroone.star.project.s2.accept.DecisionStatus;
import com.zeroone.star.project.s2.accept.S2AcceptException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 契约 IT：{@code harness/plans/s2-acceptance-write-contract.md} §7 的 6 条真库验收。
 *
 * <p><b>本类当前预期为红，不是回归。</b>其中 4 条断言的是 G3（Java 侧写端点 + 仓储扩列）尚未实现的行为，
 * 红的目的是把契约钉成可执行判据，并留下「今天到底落了什么」的实测证据——契约 §0 说的危险正是
 * 「插入不报错、只是静默落 DB 默认值」，只有真跑一次才能证明它确实存在。</p>
 *
 * <p>用例与契约 §7 的对应：</p>
 * <ol>
 *   <li>{@code contract1} → §7-1：insert 后按 {@code record_id} 回读，D 组 15 列取值与契约表一致；</li>
 *   <li>{@code contract2} → §7-2：同幂等键 + 同内容 → 重放，行数不变；</li>
 *   <li>{@code contract3} → §7-3：同键不同 {@code rule_cell_code} → 409 且错误体带旧/新码；</li>
 *   <li>{@code contract4} → §7-4：{@code accept_qty = 0} → 409 且不留半行；</li>
 *   <li>{@code contract5a/5b} → §7-5：{@code GREEN} 首写即 {@code DIRECT_ACCEPTED}；终态无出边；</li>
 *   <li>{@code contract6} → §7-6：{@code SPECIAL_ACCEPTED} 缺 {@code proposal_id} 或
 *       {@code applied_approval_seq} → 拒绝。</li>
 * </ol>
 *
 * <p>§7-5 拆成两条：前半（首写初值）与后半（否决门闩）今天的状态不同，拆开才能分别定位。
 * 全部用例只用仓储 / 状态门这两个既有 API 加原生 SQL 回读，<b>不依赖任何 HTTP 端点</b>，
 * 所以端点未落地也能编译运行。</p>
 *
 * <p>用独立 schema {@code s2_acc_contract_it}，默认不碰开发库；连不上则跳过并保持「未验证」，不制造假绿。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S2AcceptanceWriteContractMySqlIT {

    private static final String IT_SCHEMA = "s2_acc_contract_it";
    private static final String MIGRATION = "migrate_s2_acceptance.sql";

    private static final String HOST = System.getProperty("s2.acc.contract.it.host", "192.168.89.128");
    private static final String PORT = System.getProperty("s2.acc.contract.it.port", "3306");
    private static final String USER = System.getProperty("s2.acc.contract.it.user", "root");
    private static final String PASSWORD = System.getProperty("s2.acc.contract.it.password", "123456");
    private static final String BASE_URL = "jdbc:mysql://" + HOST + ":" + PORT + "/";
    private static final String PARAMS = "?useSSL=false&allowPublicKeyRetrieval=true"
            + "&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=30000";

    private AcceptanceRecordRepository recordRepository;
    private AcceptanceStateGate stateGate;
    private DriverManagerDataSource dataSource;
    private TransactionTemplate transactionTemplate;

    @BeforeAll
    void setUpSchema() throws Exception {
        assumeTrue(canConnect(), "dev MySQL 不可达，跳过契约 IT（保持未验证）");
        rebuildSchema();
        dataSource = new DriverManagerDataSource(schemaUrl(), USER, PASSWORD);
        recordRepository = new AcceptanceRecordRepository(dataSource);
        stateGate = new AcceptanceStateGate(dataSource);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void cleanTables() throws SQLException {
        execute("DELETE FROM wm_s2_acceptance_record");
        execute("DELETE FROM wm_lot_channel_policy");
    }

    @AfterAll
    void tearDown() {
        if (System.getProperty("s2.acc.contract.it.keepSchema") != null || dataSource == null) {
            return;
        }
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
        } catch (SQLException e) {
            System.out.println("[IT] 清理夹具库失败（不影响结论）: " + e.getMessage());
        }
    }

    // ---------- 契约 §7 的 6 条 ----------

    @Test
    @DisplayName("契约 §7-1：insert 后按 record_id 回读，D 组 15 列取值与契约表一致")
    void contract1_insertWritesDGroupDefaults() {
        recordRepository.insert(row("acc-c1", "idem-c1", "B-05", "GREEN"));
        Map<String, Object> stored = readRow("acc-c1");
        assertNotNull(stored, "按 record_id 必须能回读到刚写入的行");

        // A/B 组抽样：证明回读链路本身没读错行
        assertEquals("idem-c1", stored.get("idempotency_key"));
        assertEquals("B-05", stored.get("rule_cell_code"));
        assertEquals("GREEN", stored.get("zone_result"));
        assertEquals(new BigDecimal("10.000"), stored.get("accept_qty"));

        // D 组 15 列：契约 §2 要求「显式写入」，不许靠 DB 默认蒙混
        assertEquals("DIRECT_ACCEPTED", stored.get("decision_status"), "§3 首写初值：GREEN 必须落 DIRECT_ACCEPTED");
        assertEquals("NA", stored.get("hold_cargo_mode"));
        assertNull(stored.get("quarantine_location_code"));
        assertNull(stored.get("quarantine_reservation_id"));
        assertNull(stored.get("vehicle_wait_deadline_at"));
        assertNull(stored.get("retest_deadline_at"));
        assertNull(stored.get("retest_deg_celsius"));
        assertEquals(0, intOf(stored.get("vetoed_flag")));
        assertNull(stored.get("veto_reason"));
        assertNull(stored.get("veto_by"));
        assertNull(stored.get("proposal_id"));
        assertNull(stored.get("applied_approval_seq"));
        assertNull(stored.get("discount_rate"));
        assertNull(stored.get("wm_in_qm_i_id"));
        assertEquals("", stored.get("pallet_id"), "§2 D 组：本片不落分托信息，即使调用方带了托盘号也必须落空串");

        // C 组 3 列：契约要求「不要显式写」，这里只断言拿到的是 DB 默认值
        assertEquals("REAL", stored.get("data_origin"));
        assertEquals(1, intOf(stored.get("version")));
        assertNotNull(stored.get("updated_at"));
    }

    @Test
    @DisplayName("契约 §7-2：同幂等键 + 同内容 → 重放，不新增行也不抛异常")
    void contract2_sameKeySameContentReplays() {
        recordRepository.insert(row("acc-c2", "idem-c2", "B-05", "GREEN"));
        // 契约 §4：同一次决策的重复投递必须视作重放，客户端不该被迫当失败处理
        recordRepository.insert(row("acc-c2", "idem-c2", "B-05", "GREEN"));

        assertEquals(1L, recordRepository.count(), "重放不得产生第二行");
        String[] found = recordRepository.findRuleCell("idem-c2");
        assertNotNull(found);
        assertEquals("B-05", found[0]);
        assertEquals("GREEN", found[1]);
    }

    @Test
    @DisplayName("契约 §7-3：同幂等键不同 rule_cell_code → 409 且错误体带旧码与新码")
    void contract3_sameKeyDifferentRuleCellConflicts() {
        recordRepository.insert(row("acc-c3", "idem-c3", "B-05", "GREEN"));

        S2AcceptException e = assertThrows(S2AcceptException.class,
                () -> recordRepository.insert(row("acc-c3", "idem-c3", "B-07", "RED_REJECT")));
        assertEquals(409, e.httpStatus());
        assertEquals("DUPLICATE_IDEMPOTENCY_KEY", e.errorCode());

        String message = e.getMessage() == null ? "" : e.getMessage();
        assertTrue(message.contains("B-05"), "错误体必须带既有码 B-05，实际: " + message);
        assertTrue(message.contains("B-07"), "错误体必须带新码 B-07，实际: " + message);
        assertEquals(1L, recordRepository.count(), "冲突不得留下第二行");
    }

    @Test
    @DisplayName("契约 §7-4：accept_qty = 0 → 409 且不留半行")
    void contract4_zeroQtyLeavesNoHalfRow() {
        AcceptanceRecordRow row = row("acc-c4", "idem-c4", "B-05", "GREEN");
        row.setAcceptQty(BigDecimal.ZERO);

        S2AcceptException e = assertThrows(S2AcceptException.class, () -> recordRepository.insert(row));
        assertEquals(409, e.httpStatus());
        assertEquals("ACCEPT_RECORD_CHECK_VIOLATION", e.errorCode());

        assertEquals(0L, recordRepository.count(), "CHECK 失败必须整行回滚，不留半行");
        assertNull(recordRepository.findRuleCell("idem-c4"));
        assertNull(readRow("acc-c4"));
    }

    @Test
    @DisplayName("契约 §7-5（前半）：GREEN 首写即 DIRECT_ACCEPTED，不得落 DB 默认的 OPEN")
    void contract5a_greenFirstWriteLandsDirectAccepted() {
        recordRepository.insert(row("acc-c5a", "idem-c5a", "B-05", "GREEN"));
        assertEquals("DIRECT_ACCEPTED", readRow("acc-c5a").get("decision_status"),
                "GREEN 落 OPEN 等于把「谁批的、批的哪一版」丢掉，且事后无法补");
    }

    @Test
    @DisplayName("契约 §7-5（后半）：否决后特采被锁内阻断，终态无任何出边")
    void contract5b_vetoedRowBlocksSpecialAcceptAndTerminalHasNoOutEdge() {
        recordRepository.insert(row("acc-c5b", "idem-c5b", "B-06", "HOLD_GRAY"));
        assertEquals("OPEN", readRow("acc-c5b").get("decision_status"), "HOLD_GRAY 首写应为 OPEN");

        Boolean vetoed = transactionTemplate.execute(tx -> stateGate.veto("acc-c5b", "QC-FAIL-01", "u-qa"));
        assertTrue(Boolean.TRUE.equals(vetoed), "OPEN 行首次否决应置位成功");

        Map<String, Object> afterVeto = readRow("acc-c5b");
        assertEquals("VETOED_REJECTED", afterVeto.get("decision_status"));
        assertEquals(1, intOf(afterVeto.get("vetoed_flag")));
        int version = intOf(afterVeto.get("version"));
        assertEquals(2, version, "否决必须涨版本");

        S2AcceptException blocked = assertThrows(S2AcceptException.class,
                () -> transactionTemplate.executeWithoutResult(tx ->
                        stateGate.transition("acc-c5b", version, DecisionStatus.SPECIAL_ACCEPTED)));
        assertEquals(409, blocked.httpStatus());
        assertEquals("ACCEPTANCE_VETOED", blocked.errorCode());

        S2AcceptException terminal = assertThrows(S2AcceptException.class,
                () -> transactionTemplate.executeWithoutResult(tx ->
                        stateGate.transition("acc-c5b", version, DecisionStatus.DIRECT_ACCEPTED)));
        assertEquals(409, terminal.httpStatus());
        assertEquals("INVALID_TRANSITION", terminal.errorCode());

        assertEquals("VETOED_REJECTED", readRow("acc-c5b").get("decision_status"), "被拒的跃迁不得改状态");
    }

    @Test
    @DisplayName("契约 §7-6：SPECIAL_ACCEPTED 缺 proposal_id 或 applied_approval_seq → 拒绝且不留半态")
    void contract6_specialAcceptedRequiresProposalAndApprovalSeq() {
        recordRepository.insert(row("acc-c6", "idem-c6", "B-06", "HOLD_GRAY"));
        int version = intOf(readRow("acc-c6").get("version"));

        S2AcceptException e = assertThrows(S2AcceptException.class,
                () -> transactionTemplate.executeWithoutResult(tx ->
                        stateGate.transition("acc-c6", version, DecisionStatus.SPECIAL_ACCEPTED)));
        assertEquals(409, e.httpStatus());
        // 契约 §6 没有为这个场景定义错误码，G3 实现时必须补一个并回填本断言
        assertNotNull(e.errorCode());
        assertFalse(e.errorCode().trim().isEmpty(), "错误码不能为空串");

        Map<String, Object> stored = readRow("acc-c6");
        assertEquals("OPEN", stored.get("decision_status"), "被拒后状态必须仍是 OPEN");
        assertNull(stored.get("proposal_id"));
        assertNull(stored.get("applied_approval_seq"));
    }

    // ---------- 夹具 ----------

    /**
     * 造一条决策单元行。
     *
     * <p>{@code palletId} 刻意填 {@code PLT-1}：契约 §2 把 {@code pallet_id} 归到 D 组并要求本片落空串，
     * 带值入参才能证明「调用方给了托盘号也不许落库」，而不是靠 null 蒙混过关。</p>
     */
    private AcceptanceRecordRow row(String recordId, String idemKey, String ruleCell, String zone) {
        return AcceptanceRecordRow.builder()
                .recordId(recordId)
                .idempotencyKey(idemKey)
                .warehouseCode("W01")
                .imNoticeId("IM-1")
                .imNoticeItemId("IM-1-1")
                .cusCode("C01")
                .supCode("SUP-1")
                .goodsId("G01")
                .goodsBatch("LOT-1")
                .proDataRaw("2026-11-23")
                .proDataNorm(LocalDate.of(2026, 11, 23))
                .proSource("MANUAL")
                .palletId("PLT-1")
                .qcConclusion("GOOD")
                .recDegRaw("-19")
                .recDegCelsius(new BigDecimal("-19.0"))
                .goodsUnit("件")
                .baseUnit("件")
                .acceptQty(new BigDecimal("10.000"))
                .baseAcceptQty(new BigDecimal("10.000"))
                .targetMainChannel("MAIN")
                .netRatioMain(new BigDecimal("0.7000"))
                .channelEvalJson("{\"MAIN\":0.7,\"JD\":0.8}")
                .missingFieldsJson("[]")
                .ruleCellCode(ruleCell)
                .zoneResult(zone)
                .configHash("hash-1")
                .operatorId("u-test")
                .createdAt(LocalDateTime.now())
                .build();
    }

    // ---------- 回读与 schema 工具 ----------

    /** 按 {@code record_id} 用独立连接回读整行；不存在返回 null。 */
    private Map<String, Object> readRow(String recordId) {
        String sql = "SELECT * FROM wm_s2_acceptance_record WHERE record_id = ?";
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                ResultSetMetaData meta = rs.getMetaData();
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    Object value = rs.getObject(i);
                    if (value instanceof Boolean) {
                        // Connector/J 默认 tinyInt1isBit=true，会把 TINYINT(1) 读成 Boolean
                        value = ((Boolean) value) ? Integer.valueOf(1) : Integer.valueOf(0);
                    }
                    row.put(meta.getColumnLabel(i), value);
                }
                return row;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("回读失败: " + recordId + " -> " + e.getMessage(), e);
        }
    }

    private static int intOf(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        throw new IllegalStateException("期望数字列，实际拿到: " + value);
    }

    private boolean canConnect() {
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD)) {
            return conn.isValid(3);
        } catch (SQLException e) {
            return false;
        }
    }

    private void rebuildSchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(BASE_URL + PARAMS, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + IT_SCHEMA);
            st.execute("CREATE DATABASE " + IT_SCHEMA + " DEFAULT CHARACTER SET utf8mb4");
        }
        runMigration(schemaUrl());
    }

    private void runMigration(String url) {
        for (String statement : splitStatements(readMigration())) {
            executeOn(url, statement);
        }
    }

    private String readMigration() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("documents").resolve("02、项目需求").resolve("数据库").resolve(MIGRATION);
            if (Files.exists(candidate)) {
                try {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到迁移件 " + MIGRATION);
    }

    private static List<String> splitStatements(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (String line : script.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        for (String piece : sb.toString().split(";")) {
            if (!piece.trim().isEmpty()) {
                statements.add(piece.trim());
            }
        }
        return statements;
    }

    private String schemaUrl() {
        return "jdbc:mysql://" + HOST + ":" + PORT + "/" + IT_SCHEMA + PARAMS;
    }

    private void executeOn(String url, String sql) {
        try (Connection conn = DriverManager.getConnection(url, USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行失败: " + sql + " -> " + e.getMessage(), e);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(schemaUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }
}
