package com.zeroone.star.project.s2.accept;

import org.springframework.jdbc.datasource.DataSourceUtils;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;

/**
 * {@code wm_s2_acceptance_record} 的写入与回读（原生 JDBC，连接复用业务事务）。
 *
 * <p>本片只实现「落决策单元」与「按幂等键回读」，不实现执行流（veto / retest / 特采），
 * 那些属于后续 M1 的 {@code doAccept}；表结构先落地，默认没有调用方。</p>
 */
public class AcceptanceRecordRepository {

    private static final String INSERT = "INSERT INTO wm_s2_acceptance_record ("
            + "record_id, idempotency_key, warehouse_code, im_notice_id, im_notice_item_id, cus_code, sup_code,"
            + " goods_id, goods_batch, pro_data_raw, pro_data_norm, pro_source, pallet_id, qc_conclusion,"
            + " rec_deg_raw, rec_deg_celsius, goods_unit, base_unit, accept_qty, base_accept_qty,"
            + " target_main_channel, net_ratio_main, channel_eval_json, missing_fields_json, rule_cell_code,"
            + " zone_result, config_hash, operator_id, created_at,"
            // D 组 14 列：契约要求「显式写入默认值」，让「没人管」在代码里看得见
            + " decision_status, hold_cargo_mode, quarantine_location_code, quarantine_reservation_id,"
            + " vehicle_wait_deadline_at, retest_deadline_at, retest_deg_celsius,"
            + " vetoed_flag, veto_reason, veto_by, proposal_id, applied_approval_seq, discount_rate, wm_in_qm_i_id)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String FIND_BY_KEY =
            "SELECT rule_cell_code, zone_result FROM wm_s2_acceptance_record WHERE idempotency_key = ?";

    /** 撞键后回读既有行，用于「同内容视作重放」。 */
    private static final String FIND_REPLAY =
            "SELECT record_id, rule_cell_code, zone_result FROM wm_s2_acceptance_record WHERE idempotency_key = ?";

    private final DataSource dataSource;

    public AcceptanceRecordRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 写入一条决策单元，返回本次生效的 {@code record_id}（撞键且内容相同时返回既有行的主键）。
     *
     * <p>撞键语义按契约 §4：同 {@code rule_cell_code} + 同 {@code zone_result} 视作同一次决策的重复投递，
     * 直接回放既有行；两者任一不同才是真冲突，返回 409 并在错误体里带上旧码与新码。
     * CHECK 失败返回 409（整行回滚，不留半行），缺表返回 503。</p>
     */
    public String insert(AcceptanceRecordRow row) {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(INSERT)) {
            int i = 1;
            ps.setString(i++, row.getRecordId());
            ps.setString(i++, row.getIdempotencyKey());
            ps.setString(i++, defaultIfNull(row.getWarehouseCode(), "W01"));
            ps.setString(i++, row.getImNoticeId());
            ps.setString(i++, row.getImNoticeItemId());
            ps.setString(i++, row.getCusCode());
            setStringOrNull(ps, i++, row.getSupCode());
            ps.setString(i++, row.getGoodsId());
            ps.setString(i++, defaultIfNull(row.getGoodsBatch(), ""));
            setStringOrNull(ps, i++, row.getProDataRaw());
            setDateOrNull(ps, i++, row.getProDataNorm());
            ps.setString(i++, defaultIfNull(row.getProSource(), "MANUAL"));
            // D 组约定：本片不落分托信息，调用方带了托盘号也一律写空串
            ps.setString(i++, "");
            setStringOrNull(ps, i++, row.getQcConclusion());
            setStringOrNull(ps, i++, row.getRecDegRaw());
            setDecimalOrNull(ps, i++, row.getRecDegCelsius());
            ps.setString(i++, row.getGoodsUnit());
            ps.setString(i++, row.getBaseUnit());
            ps.setBigDecimal(i++, row.getAcceptQty());
            ps.setBigDecimal(i++, row.getBaseAcceptQty());
            setStringOrNull(ps, i++, row.getTargetMainChannel());
            setDecimalOrNull(ps, i++, row.getNetRatioMain());
            setStringOrNull(ps, i++, row.getChannelEvalJson());
            setStringOrNull(ps, i++, row.getMissingFieldsJson());
            ps.setString(i++, row.getRuleCellCode());
            ps.setString(i++, row.getZoneResult());
            ps.setString(i++, row.getConfigHash());
            ps.setString(i++, row.getOperatorId());
            if (row.getCreatedAt() == null) {
                ps.setTimestamp(i++, new Timestamp(System.currentTimeMillis()));
            } else {
                ps.setTimestamp(i++, Timestamp.valueOf(row.getCreatedAt()));
            }
            // D 组 14 列：显式写入契约表规定的取值，绝不依赖 DB 默认值
            ps.setString(i++, initialDecisionStatus(row.getZoneResult()).name());
            ps.setString(i++, "NA");
            setStringOrNull(ps, i++, null);
            setStringOrNull(ps, i++, null);
            setTimestampOrNull(ps, i++, null);
            setTimestampOrNull(ps, i++, null);
            setDecimalOrNull(ps, i++, null);
            ps.setInt(i++, 0);
            setStringOrNull(ps, i++, null);
            setStringOrNull(ps, i++, null);
            setStringOrNull(ps, i++, null);
            ps.setNull(i++, Types.BIGINT);
            setDecimalOrNull(ps, i++, null);
            setStringOrNull(ps, i++, null);
            ps.executeUpdate();
            return row.getRecordId();
        } catch (SQLException e) {
            if (isDuplicateKey(e)) {
                return replayOrConflict(row);
            }
            throw translate(e, row.getIdempotencyKey());
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    /**
     * 撞键后决定「重放」还是「冲突」。
     *
     * <p>回读用独立连接：撞键异常已经把当前语句的事务标记为回滚，在同一条连接上再查会拿到
     * {@code Connection is read-only} / 事务中止错误，反而掩盖真实原因。</p>
     */
    private String replayOrConflict(AcceptanceRecordRow row) {
        String[] existing = findReplay(row.getIdempotencyKey());
        if (existing == null) {
            throw S2AcceptException.conflict("DUPLICATE_IDEMPOTENCY_KEY",
                    "幂等键已存在但回读不到行（并发删除？）: " + row.getIdempotencyKey());
        }
        boolean sameRuleCell = java.util.Objects.equals(existing[1], row.getRuleCellCode());
        boolean sameZone = java.util.Objects.equals(existing[2], row.getZoneResult());
        if (sameRuleCell && sameZone) {
            return existing[0];
        }
        throw S2AcceptException.conflict("DUPLICATE_IDEMPOTENCY_KEY",
                "幂等键冲突: " + row.getIdempotencyKey()
                        + "，既有 " + existing[1] + "/" + existing[2]
                        + "，新 " + row.getRuleCellCode() + "/" + row.getZoneResult());
    }

    /** 契约 §3 的首写初值：只有 GREEN / RED_REJECT 直接落终态，其余留 OPEN。 */
    private static DecisionStatus initialDecisionStatus(String zoneResult) {
        if ("GREEN".equals(zoneResult)) {
            return DecisionStatus.DIRECT_ACCEPTED;
        }
        if ("RED_REJECT".equals(zoneResult)) {
            return DecisionStatus.REJECTED_RETURNED;
        }
        return DecisionStatus.OPEN;
    }

    /** 撞键后回读既有行的 {@code [record_id, rule_cell_code, zone_result]}；不存在返回 null。 */
    public String[] findReplay(String idempotencyKey) {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(FIND_REPLAY)) {
            ps.setString(1, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new String[]{rs.getString(1), rs.getString(2), rs.getString(3)};
            }
        } catch (SQLException e) {
            throw translate(e, idempotencyKey);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    private static boolean isDuplicateKey(SQLException e) {
        return e.getErrorCode() == 1062 || "23000".equals(e.getSQLState());
    }

    /** 按幂等键回读判定结果；不存在返回 null。 */
    public String[] findRuleCell(String idempotencyKey) {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(FIND_BY_KEY)) {
            ps.setString(1, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new String[]{rs.getString(1), rs.getString(2)};
            }
        } catch (SQLException e) {
            throw translate(e, idempotencyKey);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    /** 统计记录条数（测试与运维体检用）。 */
    public long count() {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM wm_s2_acceptance_record")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw translate(e, null);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    private RuntimeException translate(SQLException e, String key) {
        int code = e.getErrorCode();
        String state = e.getSQLState();
        if (code == 1062) {
            return S2AcceptException.conflict("DUPLICATE_IDEMPOTENCY_KEY", "幂等键已存在: " + key);
        }
        if (code == 3819 || code == 4025) {
            return S2AcceptException.conflict("ACCEPT_RECORD_CHECK_VIOLATION", e.getMessage());
        }
        if (code == 1146 || (state != null && "42S02".equals(state))) {
            return S2AcceptException.unavailable("ACCEPT_RECORD_UNAVAILABLE", e.getMessage());
        }
        if (code == 1205) {
            return S2AcceptException.conflict("ACCEPT_RECORD_LOCK_TIMEOUT", e.getMessage());
        }
        if (code == 1213) {
            return S2AcceptException.conflict("ACCEPT_RECORD_DEADLOCK", e.getMessage());
        }
        return new IllegalStateException("写入 wm_s2_acceptance_record 失败: " + e.getMessage(), e);
    }

    private static String defaultIfNull(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static void setStringOrNull(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setDecimalOrNull(PreparedStatement ps, int index, BigDecimal value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static void setDateOrNull(PreparedStatement ps, int index, java.time.LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DATE);
        } else {
            ps.setDate(index, Date.valueOf(value));
        }
    }

    private static void setTimestampOrNull(PreparedStatement ps, int index, Timestamp value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(index, value);
        }
    }
}
