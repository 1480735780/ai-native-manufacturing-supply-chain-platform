package com.zeroone.star.project.s2.uptask;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>
 * {@code wm_up_task} 的写口与读口（原生 JDBC）。
 * </p>
 *
 * <p>
 * 为什么不用 MyBatis-Plus：本表要被 S2 状态机、Stale 扫描、以及后续上架流程
 * 在<b>同一业务事务</b>里写，且需要「带版本与前置状态的条件更新」这种
 * 原子语义；用 {@code DataSourceUtils} 拿当前事务连接最直接，
 * 也避免 j6/j7 各自再养一套 Mapper。
 * </p>
 *
 * <p>
 * 三条写规则：① 创建走唯一键 {@code uk_up_task_idem} 做幂等，撞键即回读既有任务；
 * ② 状态流转一律带 {@code status = ? AND version = ?} 条件，失败返回 false 由调用方决定
 * 是重读还是报冲突；③ 上架数量只增不减，且由 SQL 条件 {@code shelved_qty + ? <= total_qty}
 * 兜底（DDL 的 {@code chk_up_task_qty} 是最后一道防线，命中会报 MySQL 3819）。
 * </p>
 *
 * @author S2-M0a
 */
@Component
public class WmUpTaskRepository {

    private static final Logger log = LoggerFactory.getLogger(WmUpTaskRepository.class);

    private static final int ER_DUP_ENTRY = 1062;
    private static final int ER_CHECK_CONSTRAINT_VIOLATED = 3819;
    private static final int ER_NO_SUCH_TABLE = 1146;
    private static final int ER_LOCK_WAIT_TIMEOUT = 1205;
    private static final int ER_LOCK_DEADLOCK = 1213;

    private static final String SQL_INSERT =
            "INSERT INTO wm_up_task (task_id, idempotency_key, warehouse_code, im_notice_id, order_type_code,"
                    + " wm_in_qm_i_id, acceptance_record_id, cus_code, goods_id, goods_batch, pro_data,"
                    + " special_accept_flag, pallet_id, base_unit, total_qty, shelved_qty, pallet_count,"
                    + " soft_criteria_missing, target_location_code, status, recommend_plan_json, proposal_id,"
                    + " data_origin) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'CREATED',?,?,?)";

    private static final String SQL_SELECT_BY_ID =
            "SELECT task_id, idempotency_key, warehouse_code, wm_in_qm_i_id, status, total_qty, shelved_qty,"
                    + " version, updated_at FROM wm_up_task WHERE task_id = ?";

    private static final String SQL_SELECT_BY_IDEM =
            "SELECT task_id FROM wm_up_task WHERE idempotency_key = ?";

    private static final String SQL_TRANSITION =
            "UPDATE wm_up_task SET status = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP(3)"
                    + " WHERE task_id = ? AND status = ? AND version = ?";

    private static final String SQL_ADD_SHELVED =
            "UPDATE wm_up_task SET shelved_qty = shelved_qty + ?, version = version + 1,"
                    + " updated_at = CURRENT_TIMESTAMP(3)"
                    + " WHERE task_id = ? AND version = ? AND shelved_qty + ? <= total_qty";

    private static final String SQL_LIST_OPEN =
            "SELECT task_id, idempotency_key, warehouse_code, wm_in_qm_i_id, status, total_qty, shelved_qty,"
                    + " version, updated_at FROM wm_up_task"
                    + " WHERE warehouse_code = ? AND status NOT IN ('COMPLETED','CANCELLED','EXPIRED')"
                    + " ORDER BY created_at ASC LIMIT ?";

    private final DataSource dataSource;

    public WmUpTaskRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 创建任务；同一 {@code idempotency_key} 重复调用返回既有 {@code task_id}（幂等重放）。
     *
     * @return 任务 id（新生成或既有）
     * @throws UpTaskException 400 校验/约束失败、409 并发抢占、503 表缺失
     */
    public String create(WmUpTaskDraft draft) {
        draft.validate();
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try {
            String taskId = newTaskId();
            try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT)) {
                bind(ps, taskId, draft);
                ps.executeUpdate();
            }
            return taskId;
        } catch (SQLIntegrityConstraintViolationException e) {
            // 唯一键冲突：幂等重放，回读既有任务 id
            return replayExisting(draft.getIdempotencyKey());
        } catch (SQLException e) {
            throw translate(e, "创建上架任务失败");
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    public Optional<WmUpTaskRow> find(String taskId) {
        if (taskId == null || taskId.trim().isEmpty()) {
            return Optional.empty();
        }
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(SQL_SELECT_BY_ID)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.<WmUpTaskRow>empty();
            }
        } catch (SQLException e) {
            throw translate(e, "查询上架任务失败");
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    /**
     * 状态流转：只允许沿 {@link UpTaskStatus#canMoveTo} 的边，且必须命中
     * {@code status = from AND version = expectedVersion} 这一行。
     *
     * @return 是否命中；false 表示并发已被别人改过或前置状态不符，调用方应重读后决定
     * @throws UpTaskException 400 非法跃迁（不落库）
     */
    public boolean transition(String taskId, UpTaskStatus from, UpTaskStatus to, int expectedVersion) {
        if (!from.canMoveTo(to)) {
            throw UpTaskException.badRequest("UP_TASK_ILLEGAL_TRANSITION",
                    "不允许的状态跃迁: " + from + " -> " + to);
        }
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(SQL_TRANSITION)) {
            ps.setString(1, to.name());
            ps.setString(2, taskId);
            ps.setString(3, from.name());
            ps.setInt(4, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw translate(e, "流转上架任务状态失败");
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    /**
     * 累加上架数量。SQL 自带 {@code shelved_qty + ? <= total_qty} 条件，
     * 命中 DDL 的 CHECK（3819）则转成 409。
     *
     * @param delta 本次上架数量，必须为正
     * @return 是否命中
     */
    public boolean recordShelved(String taskId, BigDecimal delta, int expectedVersion) {
        if (delta == null || delta.signum() <= 0) {
            throw UpTaskException.badRequest("UP_TASK_SHELVED_DELTA",
                    "本次上架数量必须为正: " + delta);
        }
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(SQL_ADD_SHELVED)) {
            ps.setBigDecimal(1, delta);
            ps.setString(2, taskId);
            ps.setInt(3, expectedVersion);
            ps.setBigDecimal(4, delta);
            if (ps.executeUpdate() == 1) {
                return true;
            }
        } catch (SQLException e) {
            UpTaskException translated = translate(e, "登记上架数量失败");
            if (translated.errorCode().startsWith("UP_TASK_CHECK")) {
                throw UpTaskException.conflict("UP_TASK_OVER_SHELVED",
                        "上架数量超过任务总量，已拒绝本次登记");
            }
            throw translated;
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
        // UPDATE 条件里同时包含「版本」与「不超总量」，命中 0 行时必须分清是哪一种：
        // 版本没被人并发改过，那就只可能是超量——这时要报 409，而不是含糊地返回 false
        // 让调用方以为可以重试。
        Optional<WmUpTaskRow> current = find(taskId);
        if (current.isPresent() && current.get().version() == expectedVersion
                && current.get().shelvedQty().add(delta).compareTo(current.get().totalQty()) > 0) {
            throw UpTaskException.conflict("UP_TASK_OVER_SHELVED",
                    "上架数量超过任务总量：" + current.get().shelvedQty() + " + " + delta
                            + " > " + current.get().totalQty());
        }
        return false;
    }

    /** 列出未终结任务（给作业台/7 读口用），按创建时间升序。 */
    public List<WmUpTaskRow> listOpen(String warehouseCode, int limit) {
        if (warehouseCode == null || warehouseCode.trim().isEmpty()) {
            throw UpTaskException.badRequest("UP_TASK_WAREHOUSE_BLANK", "仓库编码为空");
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(SQL_LIST_OPEN)) {
            ps.setString(1, warehouseCode.trim());
            ps.setInt(2, safeLimit);
            try (ResultSet rs = ps.executeQuery()) {
                List<WmUpTaskRow> rows = new ArrayList<>();
                while (rs.next()) {
                    rows.add(map(rs));
                }
                return rows;
            }
        } catch (SQLException e) {
            throw translate(e, "查询未结上架任务失败");
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    /** 断言当前线程确实处在事务里；状态流转必须与业务写同事务。 */
    public static void assertInTransaction(String action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("上架任务「" + action + "」必须在事务内调用");
        }
    }

    private String replayExisting(String idempotencyKey) {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(SQL_SELECT_BY_IDEM)) {
            ps.setString(1, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String existing = rs.getString(1);
                    log.info("幂等键 {} 已存在，复用任务 {}", idempotencyKey, existing);
                    return existing;
                }
            }
            throw UpTaskException.conflict("UP_TASK_IDEM_RACE", "幂等键冲突但读不到既有任务: " + idempotencyKey);
        } catch (SQLException e) {
            throw translate(e, "回读幂等任务失败");
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    private static void bind(PreparedStatement ps, String taskId, WmUpTaskDraft d) throws SQLException {
        ps.setString(1, taskId);
        ps.setString(2, d.getIdempotencyKey().trim());
        ps.setString(3, d.getWarehouseCode().trim());
        ps.setString(4, d.getImNoticeId().trim());
        ps.setString(5, d.getOrderTypeCode() == null ? "01" : d.getOrderTypeCode().trim());
        ps.setString(6, d.getWmInQmIId().trim());
        ps.setString(7, d.getAcceptanceRecordId());
        ps.setString(8, d.getCusCode().trim());
        ps.setString(9, d.getGoodsId().trim());
        ps.setString(10, d.getGoodsBatch() == null ? "" : d.getGoodsBatch());
        ps.setString(11, d.getProData() == null ? "" : d.getProData());
        ps.setBoolean(12, d.isSpecialAcceptFlag());
        ps.setString(13, d.getPalletId() == null ? "" : d.getPalletId());
        ps.setString(14, d.getBaseUnit().trim());
        ps.setBigDecimal(15, d.getTotalQty());
        ps.setBigDecimal(16, d.getShelvedQty());
        ps.setInt(17, d.getPalletCount());
        ps.setBoolean(18, d.isSoftCriteriaMissing());
        ps.setString(19, d.getTargetLocationCode());
        ps.setString(20, d.getRecommendPlanJson());
        ps.setString(21, d.getProposalId());
        ps.setString(22, d.getDataOrigin() == null ? "REAL" : d.getDataOrigin().trim());
    }

    private UpTaskException translate(SQLException e, String action) {
        int code = e.getErrorCode();
        String state = e.getSQLState();
        String message = action + "：" + e.getMessage();
        if (code == ER_DUP_ENTRY) {
            return UpTaskException.conflict("UP_TASK_DUPLICATE", message);
        }
        if (code == ER_CHECK_CONSTRAINT_VIOLATED) {
            return UpTaskException.conflict("UP_TASK_CHECK_3819", message);
        }
        if (code == ER_LOCK_WAIT_TIMEOUT) {
            return UpTaskException.conflict("UP_TASK_LOCK_BUSY", message);
        }
        if (code == ER_LOCK_DEADLOCK) {
            return UpTaskException.conflict("UP_TASK_DEADLOCK", message);
        }
        if (code == ER_NO_SUCH_TABLE || "42S02".equals(state)) {
            return UpTaskException.unavailable("UP_TASK_TABLE_MISSING",
                    "wm_up_task 未落地，请先执行 migrate_s2_up_task.sql");
        }
        return UpTaskException.unavailable("UP_TASK_SQL_ERROR", message);
    }

    private static WmUpTaskRow map(ResultSet rs) throws SQLException {
        Timestamp updatedAt = rs.getTimestamp("updated_at");
        return new WmUpTaskRow(rs.getString("task_id"), rs.getString("idempotency_key"),
                rs.getString("warehouse_code"), rs.getString("wm_in_qm_i_id"),
                UpTaskStatus.parse(rs.getString("status")), rs.getBigDecimal("total_qty"),
                rs.getBigDecimal("shelved_qty"), rs.getInt("version"), updatedAt);
    }

    private static String newTaskId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
