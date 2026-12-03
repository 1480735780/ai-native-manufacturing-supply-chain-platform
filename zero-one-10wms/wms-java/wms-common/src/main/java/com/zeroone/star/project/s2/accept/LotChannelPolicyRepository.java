package com.zeroone.star.project.s2.accept;

import org.springframework.jdbc.datasource.DataSourceUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/**
 * {@code wm_lot_channel_policy} 的幂等写入与按 7 列唯一键回读。
 *
 * <p>语义：同一个「库位 × 托盘 × 批次」重复落标时只更新渠道集合与隔离标记，{@code version + 1}，
 * 不产生第二行——这正是 7 列唯一键要防的「同托盘双批次撞键」。</p>
 */
public class LotChannelPolicyRepository {

    private static final String UPSERT = "INSERT INTO wm_lot_channel_policy ("
            + "policy_id, warehouse_code, cus_code, goods_id, goods_batch, pro_data, location_code, pallet_id,"
            + " pro_source, allowed_channels, blocked_channels, special_accept_flag, source_record_id, version)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,1)"
            + " ON DUPLICATE KEY UPDATE allowed_channels = ?, blocked_channels = ?, special_accept_flag = ?,"
            + " pro_source = ?, source_record_id = ?, version = version + 1";

    private static final String FIND = "SELECT policy_id, allowed_channels, blocked_channels,"
            + " special_accept_flag, pro_source, source_record_id, version"
            + " FROM wm_lot_channel_policy"
            + " WHERE warehouse_code=? AND cus_code=? AND goods_id=? AND goods_batch=?"
            + " AND pro_data=? AND location_code=? AND pallet_id=?";

    private final DataSource dataSource;

    public LotChannelPolicyRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 幂等 upsert；返回真正生效的 policy_id（新建时用入参，已存在时用库里那行）。 */
    public String upsert(LotChannelPolicyRow row) {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(UPSERT)) {
            int i = 1;
            ps.setString(i++, defaultIfNull(row.getPolicyId(), UUID.randomUUID().toString()));
            ps.setString(i++, defaultIfNull(row.getWarehouseCode(), "W01"));
            ps.setString(i++, row.getCusCode());
            ps.setString(i++, row.getGoodsId());
            ps.setString(i++, defaultIfNull(row.getGoodsBatch(), ""));
            ps.setString(i++, defaultIfNull(row.getProData(), ""));
            ps.setString(i++, defaultIfNull(row.getLocationCode(), ""));
            ps.setString(i++, defaultIfNull(row.getPalletId(), ""));
            ps.setString(i++, row.getProSource());
            ps.setString(i++, defaultIfNull(row.getAllowedChannels(), "ALL"));
            ps.setString(i++, defaultIfNull(row.getBlockedChannels(), "[]"));
            ps.setInt(i++, row.isSpecialAcceptFlag() ? 1 : 0);
            ps.setString(i++, row.getSourceRecordId());
            ps.setString(i++, defaultIfNull(row.getAllowedChannels(), "ALL"));
            ps.setString(i++, defaultIfNull(row.getBlockedChannels(), "[]"));
            ps.setInt(i++, row.isSpecialAcceptFlag() ? 1 : 0);
            ps.setString(i++, row.getProSource());
            ps.setString(i, row.getSourceRecordId());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw translate(e, row);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
        LotChannelPolicyRow stored = find(row.getWarehouseCode(), row.getCusCode(), row.getGoodsId(),
                row.getGoodsBatch(), row.getProData(), row.getLocationCode(), row.getPalletId());
        return stored == null ? row.getPolicyId() : stored.getPolicyId();
    }

    /** 按 7 列唯一键回读；不存在返回 null。 */
    public LotChannelPolicyRow find(String warehouseCode, String cusCode, String goodsId, String goodsBatch,
                                    String proData, String locationCode, String palletId) {
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(FIND)) {
            ps.setString(1, defaultIfNull(warehouseCode, "W01"));
            ps.setString(2, cusCode);
            ps.setString(3, goodsId);
            ps.setString(4, defaultIfNull(goodsBatch, ""));
            ps.setString(5, defaultIfNull(proData, ""));
            ps.setString(6, defaultIfNull(locationCode, ""));
            ps.setString(7, defaultIfNull(palletId, ""));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return LotChannelPolicyRow.builder()
                        .policyId(rs.getString(1))
                        .warehouseCode(warehouseCode)
                        .cusCode(cusCode)
                        .goodsId(goodsId)
                        .goodsBatch(goodsBatch)
                        .proData(proData)
                        .locationCode(locationCode)
                        .palletId(palletId)
                        .allowedChannels(rs.getString(2))
                        .blockedChannels(rs.getString(3))
                        .specialAcceptFlag(rs.getInt(4) != 0)
                        .proSource(rs.getString(5))
                        .sourceRecordId(rs.getString(6))
                        .version(rs.getInt(7))
                        .build();
            }
        } catch (SQLException e) {
            throw translate(e, null);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    private RuntimeException translate(SQLException e, LotChannelPolicyRow row) {
        int code = e.getErrorCode();
        String state = e.getSQLState();
        if (code == 3819 || code == 4025) {
            return S2AcceptException.conflict("LOT_POLICY_CHECK_VIOLATION",
                    "特采隔离标必须锚定托盘或库位（chk_special_isolation_anchor）: " + e.getMessage());
        }
        if (code == 1146 || (state != null && "42S02".equals(state))) {
            return S2AcceptException.unavailable("LOT_POLICY_UNAVAILABLE", e.getMessage());
        }
        if (code == 1205) {
            return S2AcceptException.conflict("LOT_POLICY_LOCK_TIMEOUT", e.getMessage());
        }
        if (code == 1213) {
            return S2AcceptException.conflict("LOT_POLICY_DEADLOCK", e.getMessage());
        }
        if (code == 1406) {
            return new IllegalArgumentException("wm_lot_channel_policy 字段超长: " + e.getMessage(), e);
        }
        return new IllegalStateException("写入 wm_lot_channel_policy 失败: " + e.getMessage(), e);
    }

    private static String defaultIfNull(String value, String fallback) {
        return value == null ? fallback : value;
    }


}
