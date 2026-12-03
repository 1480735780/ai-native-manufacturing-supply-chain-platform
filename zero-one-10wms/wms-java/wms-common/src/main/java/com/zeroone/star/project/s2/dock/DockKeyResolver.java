package com.zeroone.star.project.s2.dock;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;

/**
 * <p>
 * 把调用方手里的「月台编号」归一成 {@code ba_platform.id}（canonical_dock_id），
 * 并带回该月台在主数据里的全部别名写法。
 * </p>
 *
 * <p>
 * 为什么需要解析而不是直接用入参：{@code ba_platform} 同时存在两个业务码——
 * {@code id}（P01/P02/P03 形态）与 {@code platform_code}（PT01 形态），
 * 而 {@code wm_plat_io.plat_id} 的历史写入没有强制口径（S2-Pre-3 审计结论：现存 0 行，
 * 但代码路径两种写法都可能出现）。A0 的锁锚必须落在同一把键上，否则同一月台会被加两把锁。
 * </p>
 *
 * <p>
 * 解析优先级（可在日志里复现）：① 入参与 {@code id} 精确相等 → 直接采用；
 * ② 否则收集 {@code platform_code} 命中的行，去重后只剩一个 {@code id} → 采用；
 * ③ 命中多行且 id 不同 → 409 {@code DOCK_KEY_AMBIGUOUS}（{@code platform_code} 上没有唯一索引，
 * 这是真实可能发生的脏数据，不能随便挑一行）；④ 零命中 → 400 {@code DOCK_KEY_UNKNOWN}。
 * </p>
 *
 * <p>
 * 刻意不做进程内缓存：{@code ba_platform} 是配置表，行数在百级，单次解析成本可忽略；
 * 一旦加缓存就必须处理跨节点失效，反而把「停用月台仍被加锁」这种错锁进来。
 * </p>
 *
 * <p>
 * 连接一律走 {@link DataSourceUtils#getConnection(DataSource)}：本类经常在
 * {@code @Transactional} 里被调用，直连连接池会另借第 2 条连接，并发量到池大小一半时
 * 就是连接池自死锁。
 * </p>
 *
 * @author S2-A0
 */
@Component
public class DockKeyResolver {

    private static final String SQL_RESOLVE =
            "SELECT `id`, `platform_code` FROM `ba_platform` "
                    + " WHERE COALESCE(`platform_del`, '0') = '0' "
                    + "   AND (`id` = ? OR `platform_code` = ?)";

    private final DataSource dataSource;

    public DockKeyResolver(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 归一单个月台编号，只要锁键。
     *
     * @param rawPlatId 调用方传的 plat_id 或 platform_code，允许前后空白
     * @return 已归一的锁键
     * @throws S2DockException 400 键为空/未知，409 键有歧义，503 月台主数据不可用
     */
    public DockKey resolve(String rawPlatId) {
        return resolveWithAliases(rawPlatId).key();
    }

    /**
     * 归一单个月台编号，并带出它在 {@code ba_platform} 里的全部写法。
     *
     * @param rawPlatId 调用方传的 plat_id 或 platform_code，允许前后空白
     * @return 锁键 + 别名集合（压台检查必须用它查全两种写法）
     * @throws S2DockException 400 键为空/未知，409 键有歧义，503 月台主数据不可用
     */
    public ResolvedDock resolveWithAliases(String rawPlatId) {
        String raw = rawPlatId == null ? "" : rawPlatId.trim();
        if (raw.isEmpty()) {
            throw S2DockException.badRequest("DOCK_KEY_BLANK", "月台编号为空，无法归一为 canonical_dock_id");
        }

        // id -> platform_code，保持查询返回顺序以便报错时人可读
        Map<String, String> rows = new LinkedHashMap<>();
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try (PreparedStatement ps = conn.prepareStatement(SQL_RESOLVE)) {
            ps.setString(1, raw);
            ps.setString(2, raw);
            ps.setQueryTimeout(5);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = trimToNull(rs.getString(1));
                    if (id == null) {
                        continue;
                    }
                    rows.putIfAbsent(id, trimToNull(rs.getString(2)));
                }
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                throw S2DockException.unavailable("DOCK_MASTER_UNAVAILABLE",
                        "月台主数据表 ba_platform 不可用：" + e.getMessage());
            }
            throw S2DockException.unavailable("DOCK_MASTER_UNAVAILABLE",
                    "解析月台编号失败：" + e.getMessage());
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }

        Set<String> matchedIds = new TreeSet<>(rows.keySet());
        if (matchedIds.isEmpty()) {
            throw S2DockException.badRequest("DOCK_KEY_UNKNOWN",
                    "月台编号 " + raw + " 在 ba_platform 中不存在或已停用");
        }
        if (matchedIds.size() > 1 && !rows.containsKey(raw)) {
            throw S2DockException.conflict("DOCK_KEY_AMBIGUOUS",
                    "月台编号 " + raw + " 命中多个 platform_code 同名行：" + matchedIds
                            + "；请改传 ba_platform.id");
        }

        String canonical = rows.containsKey(raw) ? raw : matchedIds.iterator().next();
        Set<String> aliases = new LinkedHashSet<>();
        aliases.add(raw);
        aliases.add(canonical);
        String code = rows.get(canonical);
        if (code != null) {
            aliases.add(code);
        }
        return new ResolvedDock(DockKey.of(canonical), aliases);
    }

    /**
     * 批量归一：先逐个解析，再去重并按 {@code (warehouse_code, canonical_dock_id) ASC} 排序。
     * 顺序即加锁顺序，返回的集合可直接交给 {@link DockLockAnchorGuard}。
     */
    public List<DockKey> resolveAll(Collection<String> rawPlatIds) {
        if (rawPlatIds == null || rawPlatIds.isEmpty()) {
            return new ArrayList<>();
        }
        Set<DockKey> distinct = new LinkedHashSet<>();
        for (String raw : rawPlatIds) {
            distinct.add(resolve(raw));
        }
        List<DockKey> sorted = new ArrayList<>(distinct);
        sorted.sort(DockKey::compareTo);
        return sorted;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static boolean isMissingTable(SQLException e) {
        String sqlState = e.getSQLState();
        return e.getErrorCode() == 1146 || "42S02".equals(sqlState);
    }
}
