package com.zeroone.star.project.s2.reservation;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DataSourceUtils;

/**
 * {@code wm_bin_reservation} 的写路径（S2-M0b）。
 *
 * <p><b>默认不接线</b>：本类是 M0b 的代码侧预研，没有任何业务代码引用它。
 * 真要接入，必须先满足 v2.1 §7 的两条前置——M2 容量口径终签、A6/A9 生产口径签署。</p>
 *
 * <p>三条实现要点：</p>
 * <ol>
 *   <li>活跃位唯一性交给数据库的生成列 + 唯一键（{@code uk_res_wh_holder_loc_pallet_kind_active}），
 *       业务层不查后插，避免「查了没有、插时已有」的竞态；</li>
 *   <li>过期回收按 {@code reservation_kind} 选列，{@code QUARANTINE_HOLD} / {@code RELOCATION_WAIT}
 *       只看 {@code max_hold_until}——文档原话是「严禁只扫 expires_at」；</li>
 *   <li>预占与释放都必须在业务事务内调用，连接用 {@link DataSourceUtils} 取，
 *       否则「预占成功但业务回滚」会留下无主的活跃位。</li>
 * </ol>
 */
public class S2BinReservationRepository {

    private static final String COLUMNS =
            "id, holder_id, reservation_kind, status, warehouse_code, location_code, pallet_id, "
                    + "qty, pallet_count, version, expires_at, max_hold_until, reserved_by, reserved_at";

    private static final String SQL_RESERVE =
            "INSERT INTO wm_bin_reservation "
                    + "(id, warehouse_code, location_code, cus_code, holder_id, reservation_kind, "
                    + "pallet_id, goods_id, goods_batch, pro_data, qty, pallet_count, "
                    + "volume_cm3, weight_kg, status, reserved_by, expires_at, max_hold_until) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String SQL_RELEASE =
            "UPDATE wm_bin_reservation SET status = 'RELEASED', version = version + 1, "
                    + "updated_at = CURRENT_TIMESTAMP(3) "
                    + "WHERE id = ? AND status IN ('PENDING_CAPACITY','ACTIVE','IN_PROGRESS')";

    /**
     * 过期回收：先按 kind 选列筛出到期的活跃行，再按主键更新。
     *
     * <p>写成「子查询 + 外层 UPDATE」而不是带 LIMIT 的 UPDATE，是因为 MySQL 的
     * UPDATE ... LIMIT 不支持 ORDER BY，回收顺序会变成存储顺序，无法做「先到先回收」。</p>
     */
    private static final String SQL_EXPIRE =
            "UPDATE wm_bin_reservation SET status = 'EXPIRED', version = version + 1, "
                    + "updated_at = CURRENT_TIMESTAMP(3) "
                    + "WHERE status IN ('PENDING_CAPACITY','ACTIVE','IN_PROGRESS') "
                    + "AND id IN ("
                    + "  SELECT id FROM ("
                    + "    SELECT id FROM wm_bin_reservation "
                    + "     WHERE status IN ('PENDING_CAPACITY','ACTIVE','IN_PROGRESS') "
                    + "       AND ("
                    + "            (reservation_kind IN ('QUARANTINE_HOLD','RELOCATION_WAIT')"
                    + "             AND max_hold_until < ?)"
                    + "         OR (reservation_kind NOT IN ('QUARANTINE_HOLD','RELOCATION_WAIT')"
                    + "             AND expires_at < ?)"
                    + "       ) "
                    + "     ORDER BY id LIMIT ?"
                    + "  ) pick"
                    + ")";

    private static final String SQL_ACTIVE_ID =
            "SELECT id FROM wm_bin_reservation "
                    + "WHERE warehouse_code = ? AND holder_id = ? AND location_code = ? "
                    + "AND pallet_id = ? AND reservation_kind = ? AND active_flag = 1";

    private static final String SQL_LOAD =
            "SELECT " + COLUMNS + " FROM wm_bin_reservation WHERE id = ?";

    private final DataSource dataSource;

    public S2BinReservationRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 建一条预占，返回新行 id。
     *
     * @throws S2BinReservationException 409 同槽位已有活跃预占；503 表不存在
     */
    public String reserve(BinReservationCommand command) {
        command.validate(LocalDateTime.now());
        String id = UUID.randomUUID().toString();
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_RESERVE)) {
            int i = 1;
            ps.setString(i++, id);
            ps.setString(i++, command.warehouseCode());
            ps.setString(i++, command.locationCode());
            ps.setString(i++, command.cusCode());
            ps.setString(i++, command.holderId());
            ps.setString(i++, command.kind().name());
            ps.setString(i++, command.palletId());
            ps.setString(i++, command.goodsId());
            ps.setString(i++, command.goodsBatch());
            ps.setString(i++, command.proData());
            ps.setBigDecimal(i++, command.qty());
            ps.setInt(i++, command.palletCount());
            ps.setBigDecimal(i++, command.volumeCm3());
            ps.setBigDecimal(i++, command.weightKg());
            ps.setString(i++, BinReservationStatus.PENDING_CAPACITY.name());
            ps.setString(i++, command.reservedBy());
            ps.setTimestamp(i++, Timestamp.valueOf(command.expiresAt()));
            ps.setTimestamp(i, Timestamp.valueOf(command.maxHoldUntil()));
            ps.executeUpdate();
            return id;
        } catch (SQLException e) {
            throw translate(e, command);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 释放一条预占。
     *
     * @return true 表示本次真的把活跃行改成了 RELEASED；false 表示该行已不在活跃态或不存在
     */
    public boolean release(String id) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_RELEASE)) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw translate(e, null);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * 扫一轮过期预占，返回本轮回收行数（上限 {@code limit}）。
     *
     * @param now   判定基准时间
     * @param limit 单轮上限，调用方应传 200 以内，避免长事务持锁
     */
    public int expireSweep(LocalDateTime now, int limit) {
        if (limit <= 0) {
            throw S2BinReservationException.badRequest("LIMIT_NOT_POSITIVE", "limit 必须为正数");
        }
        // 回收是批量作业，没有业务事务可挂：自己开一条自动提交的连接，避免把长事务带进调用方。
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(SQL_EXPIRE)) {
            Timestamp ts = Timestamp.valueOf(now);
            ps.setTimestamp(1, ts);
            ps.setTimestamp(2, ts);
            ps.setInt(3, limit);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw translate(e, null);
        }
    }

    /** 查某槽位当前的活跃预占 id，没有则返回 null。 */
    public String findActiveId(String warehouseCode, String holderId, String locationCode,
                               String palletId, BinReservationKind kind) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_ACTIVE_ID)) {
            ps.setString(1, warehouseCode);
            ps.setString(2, holderId);
            ps.setString(3, locationCode);
            ps.setString(4, palletId == null ? "" : palletId);
            ps.setString(5, kind.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw translate(e, null);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** 读回整行，测试与排障用；不存在返回 null。 */
    public BinReservationRow load(String id) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = connection.prepareStatement(SQL_LOAD)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new BinReservationRow(
                        rs.getString("id"),
                        rs.getString("holder_id"),
                        BinReservationKind.valueOf(rs.getString("reservation_kind")),
                        BinReservationStatus.valueOf(rs.getString("status")),
                        rs.getString("warehouse_code"),
                        rs.getString("location_code"),
                        rs.getString("pallet_id"),
                        rs.getBigDecimal("qty"),
                        rs.getInt("pallet_count"),
                        rs.getLong("version"),
                        toLocal(rs.getTimestamp("expires_at")),
                        toLocal(rs.getTimestamp("max_hold_until")),
                        rs.getString("reserved_by"),
                        toLocal(rs.getTimestamp("reserved_at")));
            }
        } catch (SQLException e) {
            throw translate(e, null);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private S2BinReservationException translate(SQLException e, BinReservationCommand command) {
        int code = e.getErrorCode();
        if (code == 1062) {
            String slot = command == null ? "" : "：" + command.slot();
            return S2BinReservationException.conflict("RESERVATION_CONFLICT",
                    "该库位槽已有活跃预占" + slot);
        }
        if (code == 1146 || "42S02".equals(e.getSQLState())) {
            return S2BinReservationException.unavailable("BIN_RESERVATION_UNAVAILABLE",
                    "wm_bin_reservation 不存在，迁移件未执行");
        }
        if (code == 1205 || code == 1213) {
            return S2BinReservationException.conflict("RESERVATION_LOCK_TIMEOUT",
                    "预占锁等待或死锁，code=" + code);
        }
        return S2BinReservationException.unavailable("BIN_RESERVATION_SQL_ERROR", e.getMessage());
    }

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    /** 仅供断言：金额/数量列必须是十进制定点，不用 double 比较。 */
    public static BigDecimal scale(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
