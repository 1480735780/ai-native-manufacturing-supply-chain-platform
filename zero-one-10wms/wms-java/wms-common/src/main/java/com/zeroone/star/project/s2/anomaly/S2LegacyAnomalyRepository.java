package com.zeroone.star.project.s2.anomaly;

import com.zeroone.star.project.s2.reservation.S2BinReservationException;
import org.springframework.jdbc.datasource.DataSourceUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code wm_s2_legacy_up_anomaly} 的检测与落表（S2-M0a「历史待上架回填多维异常」）。
 *
 * <p>三类可扫描异常：{@code NULL_OR_INVALID_BASE_QTY}、{@code OVER_SHELVED}、
 * {@code STATUS_Y_QTY_MISMATCH}；第四类 {@code MISSING_BALANCE_UNIT_UNKNOWN} 由调用方在
 * 缺少有效 {@code base_unit} 时直接写入（契约 2 分支 2），不在这里扫描。</p>
 *
 * <p>关联键固定为 {@code COALESCE(NULLIF(TRIM(u.wm_to_up_id),''), NULLIF(TRIM(u.order_id_i),'')) = q.id}：
 * 上架行优先认同 {@code wm_to_up_id}，为空才退回 {@code order_id_i}；**不允许**退化成
 * {@code cus_code + bin_id} 聚合（那会把不同批次的量混在一起）。</p>
 *
 * <p>基数非法的行只记 {@code NULL_OR_INVALID_BASE_QTY}，**跳过**后两条数值比较——否则
 * 「基数不是数」会被算成「上架量超过基数」。</p>
 *
 * <p>写入是幂等 upsert：{@code INSERT IGNORE} 建行，随后 {@code UPDATE ... WHERE resolved_flag = 0}
 * 刷新指标。**已人工裁定（{@code resolved_flag = 1}）的行只保留原值**，重跑不会改回未裁定。</p>
 *
 * <p>方法都在调用方事务内执行（{@code DataSourceUtils}），缺表一律 503 而不是裸 SQLException。</p>
 */
public class S2LegacyAnomalyRepository {

    public static final String NULL_OR_INVALID_BASE_QTY = "NULL_OR_INVALID_BASE_QTY";
    public static final String OVER_SHELVED = "OVER_SHELVED";
    public static final String STATUS_Y_QTY_MISMATCH = "STATUS_Y_QTY_MISMATCH";

    /** 上架行到待上架行的关联键。 */
    private static final String LINK_KEY =
            "COALESCE(NULLIF(TRIM(u.wm_to_up_id),''), NULLIF(TRIM(u.order_id_i),''))";

    /** 合法非负十进制数（允许前后空白），用于判上架行数量。 */
    private static final String VALID_UP_DEC =
            "TRIM(u.base_goodscount) REGEXP '^[0-9]+(\\\\.[0-9]+)?$'";

    /** 合法正十进制数，用于判待上架行基数（0 也算非法）。 */
    private static final String VALID_Q_BASE =
            "q.base_goodscount IS NOT NULL AND TRIM(q.base_goodscount) <> '' "
                    + "AND TRIM(q.base_goodscount) REGEXP '^[0-9]+(\\\\.[0-9]+)?$' "
                    + "AND CAST(TRIM(q.base_goodscount) AS DECIMAL(18,3)) > 0";

    private static final String AGG =
            "SELECT " + LINK_KEY + " AS link_key, COUNT(*) AS up_row_count, "
                    + "SUM(CASE WHEN " + VALID_UP_DEC
                    + " THEN CAST(TRIM(u.base_goodscount) AS DECIMAL(18,3)) ELSE 0 END) AS sum_up_base_qty, "
                    + "SUM(CASE WHEN " + VALID_UP_DEC + " THEN 0 ELSE 1 END) AS invalid_up_rows "
                    + "FROM wm_to_up_goods u WHERE " + LINK_KEY + " IS NOT NULL "
                    + "GROUP BY " + LINK_KEY;

    private static final String SELECT_NULL_OR_INVALID =
            "SELECT q.id AS wm_in_qm_i_id, '" + NULL_OR_INVALID_BASE_QTY + "' AS anomaly_type, "
                    + "q.base_goodscount AS raw_base_goodscount, "
                    + "COALESCE(u.up_row_count, 0) AS up_row_count, "
                    + "COALESCE(u.sum_up_base_qty, 0) AS sum_up_base_qty, q.bin_sta AS bin_sta "
                    + "FROM wm_in_qm_i q LEFT JOIN (" + AGG + ") u ON u.link_key = q.id "
                    + "WHERE NOT (" + VALID_Q_BASE + ") OR COALESCE(u.invalid_up_rows, 0) > 0";

    private static final String SELECT_OVER_SHELVED =
            "SELECT q.id AS wm_in_qm_i_id, '" + OVER_SHELVED + "' AS anomaly_type, "
                    + "q.base_goodscount AS raw_base_goodscount, "
                    + "u.up_row_count AS up_row_count, u.sum_up_base_qty AS sum_up_base_qty, "
                    + "q.bin_sta AS bin_sta "
                    + "FROM wm_in_qm_i q JOIN (" + AGG + ") u ON u.link_key = q.id "
                    + "WHERE (" + VALID_Q_BASE + ") AND u.invalid_up_rows = 0 "
                    + "AND u.sum_up_base_qty > CAST(TRIM(q.base_goodscount) AS DECIMAL(18,3))";

    private static final String SELECT_STATUS_Y_MISMATCH =
            "SELECT q.id AS wm_in_qm_i_id, '" + STATUS_Y_QTY_MISMATCH + "' AS anomaly_type, "
                    + "q.base_goodscount AS raw_base_goodscount, "
                    + "COALESCE(u.up_row_count, 0) AS up_row_count, "
                    + "COALESCE(u.sum_up_base_qty, 0) AS sum_up_base_qty, q.bin_sta AS bin_sta "
                    + "FROM wm_in_qm_i q LEFT JOIN (" + AGG + ") u ON u.link_key = q.id "
                    + "WHERE q.bin_sta = 'Y' AND (" + VALID_Q_BASE + ") "
                    + "AND COALESCE(u.invalid_up_rows, 0) = 0 "
                    + "AND (COALESCE(u.up_row_count, 0) = 0 OR u.sum_up_base_qty "
                    + "     <> CAST(TRIM(q.base_goodscount) AS DECIMAL(18,3)))";

    private static final String INSERT_COLUMNS =
            "INSERT IGNORE INTO wm_s2_legacy_up_anomaly "
                    + "(wm_in_qm_i_id, anomaly_type, raw_base_goodscount, up_row_count, sum_up_base_qty, bin_sta) ";

    private static final String UPDATE_METRICS =
            "UPDATE wm_s2_legacy_up_anomaly a JOIN (%s) x ON x.wm_in_qm_i_id = a.wm_in_qm_i_id "
                    + "SET a.raw_base_goodscount = x.raw_base_goodscount, "
                    + "    a.up_row_count = x.up_row_count, "
                    + "    a.sum_up_base_qty = x.sum_up_base_qty, "
                    + "    a.bin_sta = x.bin_sta "
                    + "WHERE a.anomaly_type = ? AND a.resolved_flag = 0";

    private static final String SQL_UNRESOLVED =
            "SELECT wm_in_qm_i_id FROM wm_s2_legacy_up_anomaly "
                    + "WHERE anomaly_type = ? AND resolved_flag = 0 ORDER BY detected_at, wm_in_qm_i_id LIMIT ?";

    private static final String SQL_ROW =
            "SELECT wm_in_qm_i_id, anomaly_type, raw_base_goodscount, up_row_count, sum_up_base_qty, "
                    + "bin_sta, resolved_flag FROM wm_s2_legacy_up_anomaly "
                    + "WHERE wm_in_qm_i_id = ? AND anomaly_type = ?";

    private static final String SQL_RESOLVE =
            "UPDATE wm_s2_legacy_up_anomaly SET resolved_flag = 1, resolved_by = ?, resolved_note = ? "
                    + "WHERE wm_in_qm_i_id = ? AND anomaly_type = ? AND resolved_flag = 0";

    private final DataSource dataSource;

    public S2LegacyAnomalyRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 三条扫描全跑，返回各自新插入的行数（已存在的行只刷新指标，不计入）。 */
    public ScanResult detectAll() {
        return new ScanResult(
                detect(SELECT_NULL_OR_INVALID, NULL_OR_INVALID_BASE_QTY),
                detect(SELECT_OVER_SHELVED, OVER_SHELVED),
                detect(SELECT_STATUS_Y_MISMATCH, STATUS_Y_QTY_MISMATCH));
    }

    private int detect(String selectSql, String anomalyType) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            int inserted;
            try (PreparedStatement ps = connection.prepareStatement(INSERT_COLUMNS + selectSql)) {
                inserted = ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    String.format(UPDATE_METRICS, selectSql))) {
                ps.setString(1, anomalyType);
                ps.executeUpdate();
            }
            return inserted;
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    public List<String> unresolvedIds(String anomalyType, int limit) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_UNRESOLVED)) {
            ps.setString(1, anomalyType);
            ps.setInt(2, limit);
            List<String> ids = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
            return ids;
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    public AnomalyRow load(String inQmIId, String anomalyType) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_ROW)) {
            ps.setString(1, inQmIId);
            ps.setString(2, anomalyType);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new AnomalyRow(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getBigDecimal(5), rs.getString(6), rs.getBoolean(7));
            }
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** 人工裁定：只对未裁定行生效；返回是否命中。 */
    public boolean markResolved(String inQmIId, String anomalyType, String resolvedBy, String note) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_RESOLVE)) {
            ps.setString(1, resolvedBy);
            ps.setString(2, note);
            ps.setString(3, inQmIId);
            ps.setString(4, anomalyType);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw translate(e);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private static S2BinReservationException translate(SQLException e) {
        if (e instanceof SQLIntegrityConstraintViolationException) {
            return S2BinReservationException.conflict("LEGACY_ANOMALY_CONFLICT", "历史异常写入冲突");
        }
        String sqlState = e.getSQLState();
        int code = e.getErrorCode();
        if (code == 1146 || "42S02".equals(sqlState)) {
            return S2BinReservationException.unavailable("LEGACY_ANOMALY_UNAVAILABLE",
                    "wm_s2_legacy_up_anomaly / wm_in_qm_i / wm_to_up_goods 不存在或不可见");
        }
        if (code == 1205) {
            return S2BinReservationException.conflict("LEGACY_ANOMALY_LOCK_TIMEOUT", "扫描遇到锁等待超时");
        }
        if (code == 1213) {
            return S2BinReservationException.conflict("LEGACY_ANOMALY_DEADLOCK", "扫描遇到死锁，可重试");
        }
        throw new IllegalStateException("历史异常扫描失败: " + e.getMessage(), e);
    }

    /** 一轮三条扫描的新插入行数。 */
    public static final class ScanResult {
        private final int nullOrInvalidBaseQty;
        private final int overShelved;
        private final int statusYQtyMismatch;

        ScanResult(int nullOrInvalidBaseQty, int overShelved, int statusYQtyMismatch) {
            this.nullOrInvalidBaseQty = nullOrInvalidBaseQty;
            this.overShelved = overShelved;
            this.statusYQtyMismatch = statusYQtyMismatch;
        }

        public int nullOrInvalidBaseQty() {
            return nullOrInvalidBaseQty;
        }

        public int overShelved() {
            return overShelved;
        }

        public int statusYQtyMismatch() {
            return statusYQtyMismatch;
        }

        public int total() {
            return nullOrInvalidBaseQty + overShelved + statusYQtyMismatch;
        }

        @Override
        public String toString() {
            return "ScanResult{NULL_OR_INVALID=" + nullOrInvalidBaseQty
                    + ", OVER_SHELVED=" + overShelved
                    + ", STATUS_Y_MISMATCH=" + statusYQtyMismatch + '}';
        }
    }
}
