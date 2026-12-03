package com.zeroone.star.project.s2.reloc;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;

/**
 * 移库腾位草稿的读写。原生 JDBC + {@link DataSourceUtils}，保证与调用方业务写同事务。
 *
 * <p>生命周期 {@code PREPARED → DISPATCHED → DONE/PARTIAL_FAILED → (DONE|FAILED_FINAL)}，
 * 每次变更带 {@code version} 期望值做乐观锁：并发下发或并发结案必须有一边收到 409。</p>
 *
 * <p><b>连接纪律</b>：连接一律用 {@code try/finally + DataSourceUtils.releaseConnection}，
 * 不能交给 try-with-resources —— 那会在块结束时真的 close 掉事务里的共享连接。</p>
 */
public class S2RelocationDraftRepository {

    private static final String COLUMNS =
            "draft_id, correlation_id, proposal_id, putaway_task_id, warehouse_code,"
                    + " src_location_code, src_pallet_id, dst_location_code, cus_code, goods_id,"
                    + " goods_batch, pro_data, move_qty, dst_reservation_id, wait_reservation_id,"
                    + " wm_move_goods_id, status, reconcile_status, data_origin, version,"
                    + " created_at, updated_at";

    private static final String SQL_LOAD =
            "SELECT " + COLUMNS + " FROM wm_s2_relocation_draft WHERE draft_id = ?";

    private static final String SQL_LOAD_FOR_UPDATE = SQL_LOAD + " FOR UPDATE";

    private static final String SQL_INSERT =
            "INSERT INTO wm_s2_relocation_draft (" + COLUMNS + ")"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String SQL_BY_CORRELATION =
            "SELECT draft_id FROM wm_s2_relocation_draft WHERE correlation_id = ?";

    private final DataSource dataSource;

    public S2RelocationDraftRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 建草稿。撞 {@code uk_reloc_corr} 说明同一 correlation 已建过，回读既有 draft_id（重放语义），
     * 而不是抛 409 —— 重试不该因为上一次已经成功而失败。
     */
    public String prepare(RelocationDraftCommand command) {
        assertInTransaction();
        command.validate();
        Object[] args = {
                command.draftId(), command.correlationId(), command.proposalId(), command.putawayTaskId(),
                command.warehouseCode(), command.srcLocationCode(), command.srcPalletId(),
                command.dstLocationCode(), command.cusCode(), command.goodsId(), command.goodsBatch(),
                command.proData(), command.moveQty(), command.dstReservationId(),
                command.waitReservationId(), null, RelocationStatus.PREPARED.name(),
                ReconcileStatus.PENDING.name(), "REAL", 1, new Timestamp(System.currentTimeMillis()),
                new Timestamp(System.currentTimeMillis())
        };
        try {
            return inConnection(conn -> {
                try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT)) {
                    bind(ps, args);
                    ps.executeUpdate();
                    return command.draftId();
                } catch (SQLException e) {
                    if (e.getErrorCode() == 1062) {
                        String existing = queryString(conn, SQL_BY_CORRELATION, command.correlationId());
                        if (existing != null) {
                            return existing;
                        }
                    }
                    throw e;
                }
            });
        } catch (SQLException e) {
            throw translate(e, "建移库草稿失败");
        }
    }

    public RelocationDraftRow load(String draftId) {
        assertInTransaction();
        try {
            return inConnection(conn -> read(conn, SQL_LOAD, draftId));
        } catch (SQLException e) {
            throw translate(e, "读取移库草稿失败");
        }
    }

    public RelocationDraftRow lockForUpdate(String draftId) {
        assertInTransaction();
        try {
            return inConnection(conn -> read(conn, SQL_LOAD_FOR_UPDATE, draftId));
        } catch (SQLException e) {
            throw translate(e, "锁定移库草稿失败");
        }
    }

    /** 下发：只能从 {@code PREPARED} 出发并带当前版本号，返回新版本号。 */
    public int markDispatched(String draftId, int expectedVersion, String wmMoveGoodsId) {
        assertInTransaction();
        String sql = "UPDATE wm_s2_relocation_draft"
                + " SET status = ?, wm_move_goods_id = ?, version = version + 1,"
                + " updated_at = CURRENT_TIMESTAMP(3)"
                + " WHERE draft_id = ? AND version = ? AND status = ?";
        int affected;
        try {
            affected = update(sql, RelocationStatus.DISPATCHED.name(), blankToNull(wmMoveGoodsId),
                    draftId, expectedVersion, RelocationStatus.PREPARED.name());
        } catch (SQLException e) {
            throw translate(e, "下发移库草稿失败");
        }
        if (affected == 1) {
            return expectedVersion + 1;
        }
        throw reject(draftId, expectedVersion, RelocationStatus.DISPATCHED);
    }

    /** 结案：{@code DISPATCHED|PARTIAL_FAILED} → {@code DONE|PARTIAL_FAILED|FAILED_FINAL}。 */
    public int finish(String draftId, int expectedVersion, RelocationStatus target) {
        assertInTransaction();
        if (target == null || target == RelocationStatus.PREPARED
                || target == RelocationStatus.DISPATCHED || target == RelocationStatus.CANCELLED) {
            throw S2RelocException.badRequest("RELOCATION_TARGET_INVALID",
                    "结案目标只能是 DONE / PARTIAL_FAILED / FAILED_FINAL，实际=" + target);
        }
        return transition(draftId, expectedVersion, target);
    }

    /** 取消：只允许 {@code PREPARED}，下发后再撤销会和已发出的移库指令冲突。 */
    public int cancel(String draftId, int expectedVersion) {
        return transition(draftId, expectedVersion, RelocationStatus.CANCELLED);
    }

    /** 人工对账：PENDING → {MANUAL_VERIFIED, OK, DRIFT_FROZEN}，MANUAL_VERIFIED → OK。 */
    public int markReconcile(String draftId, int expectedVersion, ReconcileStatus target) {
        assertInTransaction();
        if (target == null) {
            throw S2RelocException.badRequest("RECONCILE_TARGET_INVALID", "对账目标不能为空");
        }
        RelocationDraftRow current = lockForUpdate(draftId);
        if (current == null) {
            throw S2RelocException.notFound("移库草稿不存在: " + draftId);
        }
        if (current.getVersion() == null || current.getVersion() != expectedVersion) {
            throw S2RelocException.conflict("VERSION_CONFLICT",
                    "版本不符：期望 " + expectedVersion + "，库里 " + current.getVersion());
        }
        if (!current.reconcile().canTransitionTo(target)) {
            throw S2RelocException.conflict("INVALID_RECONCILE_TRANSITION",
                    "不允许 " + current.getReconcileStatus() + " -> " + target);
        }
        String sql = "UPDATE wm_s2_relocation_draft"
                + " SET reconcile_status = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP(3)"
                + " WHERE draft_id = ? AND version = ?";
        int affected;
        try {
            affected = update(sql, target.name(), draftId, expectedVersion);
        } catch (SQLException e) {
            throw translate(e, "更新对账状态失败");
        }
        if (affected != 1) {
            throw S2RelocException.conflict("VERSION_CONFLICT", "并发变更，请重读后再试: " + draftId);
        }
        return expectedVersion + 1;
    }

    // ---------- 内部实现 ----------

    private int transition(String draftId, int expectedVersion, RelocationStatus target) {
        assertInTransaction();
        RelocationDraftRow current = lockForUpdate(draftId);
        if (current == null) {
            throw S2RelocException.notFound("移库草稿不存在: " + draftId);
        }
        if (current.getVersion() == null || current.getVersion() != expectedVersion) {
            throw S2RelocException.conflict("VERSION_CONFLICT",
                    "版本不符：期望 " + expectedVersion + "，库里 " + current.getVersion());
        }
        if (!current.relocationStatus().canTransitionTo(target)) {
            throw S2RelocException.conflict("INVALID_TRANSITION",
                    "不允许 " + current.getStatus() + " -> " + target);
        }
        String sql = "UPDATE wm_s2_relocation_draft"
                + " SET status = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP(3)"
                + " WHERE draft_id = ? AND version = ?";
        int affected;
        try {
            affected = update(sql, target.name(), draftId, expectedVersion);
        } catch (SQLException e) {
            throw translate(e, "更新移库草稿状态失败");
        }
        if (affected != 1) {
            throw S2RelocException.conflict("VERSION_CONFLICT", "并发变更，请重读后再试: " + draftId);
        }
        return expectedVersion + 1;
    }

    private S2RelocException reject(String draftId, int expectedVersion, RelocationStatus target) {
        RelocationDraftRow current = load(draftId);
        if (current == null) {
            return S2RelocException.notFound("移库草稿不存在: " + draftId);
        }
        if (current.relocationStatus() != null && current.relocationStatus().canTransitionTo(target)) {
            return S2RelocException.conflict("VERSION_CONFLICT",
                    "版本不符：期望 " + expectedVersion + "，库里 " + current.getVersion());
        }
        return S2RelocException.conflict("INVALID_TRANSITION",
                "不允许 " + current.getStatus() + " -> " + target);
    }

    private RelocationDraftRow read(Connection conn, String sql, String draftId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, draftId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Timestamp created = rs.getTimestamp(21);
                Timestamp updated = rs.getTimestamp(22);
                return RelocationDraftRow.builder()
                        .draftId(rs.getString(1))
                        .correlationId(rs.getString(2))
                        .proposalId(rs.getString(3))
                        .putawayTaskId(rs.getString(4))
                        .warehouseCode(rs.getString(5))
                        .srcLocationCode(rs.getString(6))
                        .srcPalletId(rs.getString(7))
                        .dstLocationCode(rs.getString(8))
                        .cusCode(rs.getString(9))
                        .goodsId(rs.getString(10))
                        .goodsBatch(rs.getString(11))
                        .proData(rs.getString(12))
                        .moveQty(rs.getBigDecimal(13))
                        .dstReservationId(rs.getString(14))
                        .waitReservationId(rs.getString(15))
                        .wmMoveGoodsId(rs.getString(16))
                        .status(rs.getString(17))
                        .reconcileStatus(rs.getString(18))
                        .dataOrigin(rs.getString(19))
                        .version(rs.getInt(20))
                        .createdAt(created == null ? null : created.toLocalDateTime())
                        .updatedAt(updated == null ? null : updated.toLocalDateTime())
                        .build();
            }
        }
    }

    private int update(String sql, Object... args) throws SQLException {
        return inConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bind(ps, args);
                return ps.executeUpdate();
            }
        });
    }

    private String queryString(Connection conn, String sql, String arg) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, arg);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static void bind(PreparedStatement ps, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            if (value instanceof Timestamp) {
                ps.setTimestamp(i + 1, (Timestamp) value);
            } else {
                ps.setObject(i + 1, value);
            }
        }
    }

    private <T> T inConnection(SqlWork<T> work) throws SQLException {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try {
            return work.run(conn);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    private static S2RelocException translate(SQLException e, String action) {
        int code = e.getErrorCode();
        if (code == 1146 || "42S02".equals(e.getSQLState())) {
            return S2RelocException.unavailable(action + "：表不存在（迁移未执行？）");
        }
        if (code == 1205) {
            return S2RelocException.conflict("RELOCATION_DRAFT_LOCK_TIMEOUT", action + "：行锁等待超时");
        }
        if (code == 1213) {
            return S2RelocException.conflict("RELOCATION_DRAFT_DEADLOCK", action + "：死锁");
        }
        return S2RelocException.conflict("RELOCATION_DRAFT_WRITE_FAILED", action + "：" + e.getMessage());
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void assertInTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("移库草稿的读写必须在事务内调用");
        }
    }

    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }
}
