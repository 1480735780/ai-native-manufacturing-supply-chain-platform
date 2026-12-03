package com.zeroone.star.project.s2.dock;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;

/**
 * <p>
 * 场景 A0 压台阻断：一个仍在占用中的月台，不允许再落第二条月台计划。
 * </p>
 *
 * <p>
 * 口径来源与收紧说明：设计文档 §3.4 / M0b-P1-3 写的是
 * 「{@code out_data IS NULL} 按 {@code [in_data, +∞)} 硬阻断」。这里实现成
 * <b>只要该月台存在未释放（{@code out_data IS NULL} 且 {@code in_data} 非空）的行，就阻断</b>，
 * 比文档的 {@code in_data <= ?} 比较更严一档。理由是区间语义：
 * 一条 {@code [in_data, +∞)} 的占用与任何新区间都相交，因此「新计划开始得更早」同样冲突；
 * 若按文档字面只比较 {@code in_data <= 新in_data}，一条补录到更早时间的计划会从缺口溜进去。
 * 该收紧已登记在 F-114 证据的未验证/待确认项里，等 M0b 引入真正的预约时间窗再改成区间相交判定。
 * </p>
 *
 * <p>
 * 查的是「该月台的全部写法」而不是「本次入参」：库里存量可能写 {@code PT01}
 * （{@code platform_code}），新请求传的是 {@code P01}（{@code ba_platform.id}），
 * 只按入参查就会漏拦，同一月台被双占。别名集合由 {@link DockKeyResolver#resolveWithAliases(String)} 带出。
 * </p>
 *
 * <p>
 * 与 {@link DockLockAnchorGuard} 的分工：锁锚负责「串行」，本类负责「锁内重查」。
 * 必须<b>先锁后查</b>——先查后锁的话，两个并发请求都能查到「当前空闲」，然后双写。
 * </p>
 *
 * <p>
 * 连接走 {@link DataSourceUtils#getConnection(DataSource)}：本类总在
 * {@code @Transactional} 里被调用，直连连接池会另借第 2 条连接。
 * </p>
 *
 * @author S2-A0
 */
@Component
public class DockOverlapGuard {

    private static final String SQL_OPEN_OCCUPANCY_TEMPLATE =
            "SELECT `id`, `doc_id`, `in_data` FROM `wm_plat_io` "
                    + " WHERE `plat_id` IN (%s) AND `out_data` IS NULL AND `in_data` IS NOT NULL%s"
                    + " ORDER BY `in_data` ASC LIMIT 1";

    private final DataSource dataSource;

    public DockOverlapGuard(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 断言该月台没有未释放占用。
     *
     * @param dock            归一结果，别名集合用于覆盖存量两种写法
     * @param excludePlatIoId 修改场景下排除自身，新增场景传 {@code null}
     * @throws S2DockException 409 {@code DOCK_OCCUPIED}
     */
    public void assertNoOpenOccupancy(ResolvedDock dock, String excludePlatIoId) {
        List<String> args = new ArrayList<>(dock.aliasList());
        boolean exclude = excludePlatIoId != null && !excludePlatIoId.trim().isEmpty();
        String sql = String.format(SQL_OPEN_OCCUPANCY_TEMPLATE,
                placeholders(args.size()), exclude ? " AND `id` <> ?" : "");
        if (exclude) {
            args.add(excludePlatIoId.trim());
        }

        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) {
                ps.setString(i + 1, args.get(i));
            }
            ps.setQueryTimeout(5);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw S2DockException.conflict("DOCK_OCCUPIED",
                            "月台 " + dock.canonicalDockId() + "（写法 " + dock.aliasList()
                                    + "）仍被月台计划 " + rs.getString(2)
                                    + "（id=" + rs.getString(1) + "，in_data=" + rs.getTimestamp(3)
                                    + "）占用且未释放；占用区间为 [in_data, +∞)，需先办理离场或改期");
                }
            }
        } catch (SQLException e) {
            if (DockKeyResolver.isMissingTable(e)) {
                throw S2DockException.unavailable("DOCK_PLAT_IO_UNAVAILABLE",
                        "月台计划表 wm_plat_io 不可用：" + e.getMessage());
            }
            throw S2DockException.unavailable("DOCK_PLAT_IO_UNAVAILABLE",
                    "压台判定失败：" + e.getMessage());
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    private static String placeholders(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        return sb.toString();
    }
}
