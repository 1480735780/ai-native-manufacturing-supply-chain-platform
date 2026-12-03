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
            + " zone_result, config_hash, operator_id, created_at)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String FIND_BY_KEY =
            "SELECT rule_cell_code, zone_result FROM wm_s2_acceptance_record WHERE idempotency_key = ?";

    private final DataSource dataSource;

    public AcceptanceRecordRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 写入一条决策单元；幂等键撞键返回 409，CHECK 约束失败返回 409，缺表返回 503。 */
    public void insert(AcceptanceRecordRow row) {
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
            ps.setString(i++, defaultIfNull(row.getPalletId(), ""));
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
                ps.setTimestamp(i, new Timestamp(System.currentTimeMillis()));
            } else {
                ps.setTimestamp(i, Timestamp.valueOf(row.getCreatedAt()));
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw translate(e, row.getIdempotencyKey());
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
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
}
