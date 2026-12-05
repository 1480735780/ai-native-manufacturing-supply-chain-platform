package com.zeroone.star.project.s2.accept;

import org.springframework.jdbc.datasource.DataSourceUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 决策单元的<b>行锁状态门</b>：把 {@link DecisionStatus} 跃迁、乐观锁与质量否决硬门闩收在一处。
 *
 * <p>三条硬约束（v2.2 §2.5 的 {@code vetoed_flag} 与 M1 场景 B）：</p>
 * <ol>
 *   <li>任何跃迁都必须先 {@code SELECT ... FOR UPDATE} 拿到当前状态，再按 {@link DecisionStatus#canTransitionTo}
 *       校验——不允许「读一次、算一段、盲写回」；</li>
 *   <li>{@code vetoed_flag = 1} 时，{@link DecisionStatus#blockedByVeto()} 的落点（特采允收）必须被拒，
 *       且拒绝发生在锁内，不能靠调用方先查再调；</li>
 *   <li>写入带 {@code version} 与 {@code decision_status} 双守卫，命中 0 行即乐观锁冲突。</li>
 * </ol>
 *
 * <p>本类不建事务：调用方必须已开事务（否则 {@code FOR UPDATE} 的锁在语句结束即释放）。</p>
 */
public final class AcceptanceStateGate {

    private final DataSource dataSource;

    public AcceptanceStateGate(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 锁内读出的一行状态。 */
    public static final class RecordState {
        private final DecisionStatus status;
        private final boolean vetoed;
        private final int version;
        private final String proposalId;
        private final Long approvalSeq;

        RecordState(DecisionStatus status, boolean vetoed, int version,
                    String proposalId, Long approvalSeq) {
            this.status = status;
            this.vetoed = vetoed;
            this.version = version;
            this.proposalId = proposalId;
            this.approvalSeq = approvalSeq;
        }

        public DecisionStatus status() {
            return status;
        }

        public boolean vetoed() {
            return vetoed;
        }

        public int version() {
            return version;
        }

        public String proposalId() {
            return proposalId;
        }

        public Long approvalSeq() {
            return approvalSeq;
        }
    }

    /**
     * 在事务内对决策单元加行锁并读出状态。
     *
     * @throws S2AcceptException 记录不存在（409 {@code RECORD_NOT_FOUND}）或表缺失（503）
     */
    public RecordState lockState(String recordId) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            return lockState(connection, recordId);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 锁内跃迁到 {@code target}。
     *
     * @param expectedVersion 调用方读到的版本；与库中不一致即 409 {@code VERSION_CONFLICT}
     * @return 跃迁后的新版本号
     */
    public int transition(String recordId, int expectedVersion, DecisionStatus target) {
        if (target == null) {
            throw new S2AcceptException(400, "INVALID_TARGET_STATUS", "目标状态不能为空");
        }
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            RecordState state = lockState(connection, recordId);
            if (state.version() != expectedVersion) {
                throw S2AcceptException.conflict("VERSION_CONFLICT",
                        "版本冲突: 期望 v" + expectedVersion + "，实际 v" + state.version());
            }
            if (state.vetoed() && target.blockedByVeto()) {
                throw S2AcceptException.conflict("ACCEPTANCE_VETOED",
                        "该决策单元已被质量否决，禁止落 " + target);
            }
            if (!state.status().canTransitionTo(target)) {
                throw S2AcceptException.conflict("INVALID_TRANSITION",
                        "非法跃迁: " + state.status() + " -> " + target);
            }
            // 契约 §3 不变量 2：特采必须同时有 proposal_id 与 applied_approval_seq，否则追不到「谁批的、批的哪一版」
            if (target == DecisionStatus.SPECIAL_ACCEPTED
                    && (state.proposalId() == null || state.approvalSeq() == null)) {
                throw S2AcceptException.conflict("SPECIAL_ACCEPT_WITHOUT_APPROVAL",
                        "特采允收缺少审批溯源: proposal_id=" + state.proposalId()
                                + ", applied_approval_seq=" + state.approvalSeq());
            }
            return updateStatus(connection, recordId, state, target);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 锁内置质量否决：{@code vetoed_flag = 1} 且状态落到 {@code VETOED_REJECTED}。
     *
     * <p>幂等：已否决返回 {@code false}，不涨版本。只允许在 {@code OPEN} 上发起——终态已经落地，
     * 再否决会掩盖既有结论，交给人工冲正流程。</p>
     */
    public boolean veto(String recordId, String reason, String by) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            RecordState state = lockState(connection, recordId);
            if (state.vetoed()) {
                return false;
            }
            if (state.status() != DecisionStatus.OPEN) {
                throw S2AcceptException.conflict("INVALID_VETO_STATE",
                        "只有 OPEN 状态可以发起否决，当前为 " + state.status());
            }
            String sql = "UPDATE wm_s2_acceptance_record"
                    + " SET vetoed_flag = 1, veto_reason = ?, veto_by = ?,"
                    + " decision_status = ?, version = version + 1"
                    + " WHERE record_id = ? AND version = ? AND vetoed_flag = 0";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, reason);
                statement.setString(2, by);
                statement.setString(3, DecisionStatus.VETOED_REJECTED.name());
                statement.setString(4, recordId);
                statement.setInt(5, state.version());
                int affected = statement.executeUpdate();
                if (affected != 1) {
                    throw S2AcceptException.conflict("VERSION_CONFLICT",
                            "否决时版本已变化，请重读后重试: " + recordId);
                }
            }
            return true;
        } catch (SQLException e) {
            throw translate(e, recordId);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private RecordState lockState(Connection connection, String recordId) {
        String sql = "SELECT decision_status, vetoed_flag, version, proposal_id, applied_approval_seq"
                + " FROM wm_s2_acceptance_record WHERE record_id = ? FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, recordId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw S2AcceptException.conflict("RECORD_NOT_FOUND",
                            "决策单元不存在: " + recordId);
                }
                long seq = rs.getLong(5);
                Long approvalSeq = rs.wasNull() ? null : Long.valueOf(seq);
                return new RecordState(
                        DecisionStatus.parse(rs.getString(1)),
                        rs.getInt(2) != 0,
                        rs.getInt(3),
                        rs.getString(4),
                        approvalSeq);
            }
        } catch (SQLException e) {
            throw translate(e, recordId);
        }
    }

    private int updateStatus(Connection connection, String recordId, RecordState state,
                             DecisionStatus target) {
        String sql = "UPDATE wm_s2_acceptance_record"
                + " SET decision_status = ?, version = version + 1"
                + " WHERE record_id = ? AND version = ? AND decision_status = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, target.name());
            statement.setString(2, recordId);
            statement.setInt(3, state.version());
            statement.setString(4, state.status().name());
            int affected = statement.executeUpdate();
            if (affected != 1) {
                throw S2AcceptException.conflict("VERSION_CONFLICT",
                        "跃迁命中 0 行，状态已被并发修改: " + recordId);
            }
            return state.version() + 1;
        } catch (SQLException e) {
            throw translate(e, recordId);
        }
    }

    private S2AcceptException translate(SQLException e, String recordId) {
        String state = e.getSQLState();
        int code = e.getErrorCode();
        if (code == 1146 || "42S02".equals(state)) {
            return S2AcceptException.unavailable("ACCEPT_TABLE_UNAVAILABLE",
                    "wm_s2_acceptance_record 不存在，请先执行 migrate_s2_acceptance.sql");
        }
        if (code == 1205) {
            return S2AcceptException.conflict("ACCEPT_LOCK_TIMEOUT", "行锁等待超时: " + recordId);
        }
        if (code == 1213) {
            return S2AcceptException.conflict("ACCEPT_DEADLOCK", "检测到死锁，请重试: " + recordId);
        }
        return new S2AcceptException(500, "ACCEPT_STATE_SQL_ERROR",
                "决策单元状态读写失败: " + e.getMessage());
    }
}
