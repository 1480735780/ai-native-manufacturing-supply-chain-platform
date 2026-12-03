package com.zeroone.star.project.s2.dock;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>
 * 场景 A0 月台并发锁锚：把「同一月台的并发录入」串行化，且不依赖
 * {@code wm_plat_io} 上任何业务列做唯一约束。
 * </p>
 *
 * <p>
 * 加锁协议（§3.3 的可执行版本）：
 * </p>
 * <ol>
 *   <li>必须已在事务内调用——锚行的 {@code SELECT ... FOR UPDATE} 只有在事务里才有意义，
 *       自动提交下拿到即释放，等于没锁。故入口先断言
 *       {@link TransactionSynchronizationManager#isActualTransactionActive()}。</li>
 *   <li>键集合先在内存里去重，再按 {@code (warehouse_code, canonical_dock_id) ASC} 排序。
 *       多个月台的写入必须走同一升序，否则两个事务交叉加锁会稳定死锁。</li>
 *   <li>升序逐个 {@code INSERT IGNORE} 补锚行（首写者建行），随后
 *       {@code SELECT ... FOR UPDATE} 取行锁与当前版本号；版本号回传给调用方写进业务侧乐观锁。</li>
 * </ol>
 *
 * <p>
 * 用 {@link DataSourceUtils#getConnection(DataSource)} 而不是 {@code dataSource.getConnection()}：
 * 前者在 Spring 事务内返回事务绑定的那一条连接，锁才会落在业务事务里；
 * 后者会从连接池另取一条，锁随该连接关闭一起消失。
 * </p>
 *
 * @author S2-A0
 */
@Component
public class DockLockAnchorGuard {

    private static final Logger log = LoggerFactory.getLogger(DockLockAnchorGuard.class);

    static final String SQL_INSERT_ANCHOR =
            "INSERT IGNORE INTO `wm_dock_lock_anchor` (`warehouse_code`, `canonical_dock_id`, `version`) "
                    + "VALUES (?, ?, 1)";

    static final String SQL_LOCK_ANCHOR =
            "SELECT `version` FROM `wm_dock_lock_anchor` "
                    + " WHERE `warehouse_code` = ? AND `canonical_dock_id` = ? FOR UPDATE";

    private static final int LOCK_WAIT_TIMEOUT_MS = 3000;

    private final DataSource dataSource;

    public DockLockAnchorGuard(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 按升序对给定的月台键逐个加锚行锁。
     *
     * @param keys 目标月台键集合，允许重复与乱序
     * @return 键 → 当前锚版本号，顺序与加锁顺序一致
     */
    public Map<DockKey, Long> lockAll(Collection<DockKey> keys) {
        List<DockKey> ordered = normalize(keys);
        Map<DockKey, Long> versions = new LinkedHashMap<>();
        if (ordered.isEmpty()) {
            return versions;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "月台锁锚必须在事务内调用，否则行锁在语句结束即释放：" + ordered);
        }

        Connection conn = DataSourceUtils.getConnection(dataSource);
        Integer originalTimeout = null;
        try {
            originalTimeout = readLockWaitTimeout(conn);
            applyLockWaitTimeout(conn);
            for (DockKey key : ordered) {
                insertAnchor(conn, key);
                versions.put(key, lockAnchor(conn, key));
            }
            return versions;
        } catch (SQLException e) {
            throw translate(e, ordered);
        } finally {
            restoreLockWaitTimeout(conn, originalTimeout);
            DataSourceUtils.releaseConnection(conn, dataSource);
        }
    }

    /**
     * 去重 + 升序。公开是为了让 j6/j7 的用例在没有数据库时也能锁定「排序与去重」这条协议，
     * 避免有人图省事改成 HashSet 迭代顺序。
     */
    public static List<DockKey> normalize(Collection<DockKey> keys) {
        List<DockKey> ordered = new ArrayList<>();
        if (keys == null) {
            return ordered;
        }
        for (DockKey key : keys) {
            if (key == null || ordered.contains(key)) {
                continue;
            }
            ordered.add(key);
        }
        ordered.sort(DockKey::compareTo);
        return ordered;
    }

    private void insertAnchor(Connection conn, DockKey key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_ANCHOR)) {
            ps.setString(1, key.warehouseCode());
            ps.setString(2, key.canonicalDockId());
            ps.executeUpdate();
        }
    }

    private long lockAnchor(Connection conn, DockKey key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_LOCK_ANCHOR)) {
            ps.setString(1, key.warehouseCode());
            ps.setString(2, key.canonicalDockId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    // 刚 INSERT IGNORE 过，仍然取不到行只可能是并发删除或权限问题
                    throw S2DockException.unavailable("DOCK_ANCHOR_MISSING",
                            "月台锚行在加锁瞬间消失：" + key);
                }
                return rs.getLong(1);
            }
        }
    }

    /**
     * 把本会话的锁等待压到 3 秒，避免压台时线程被默认 50 秒拖死。
     *
     * <p>
     * 只动会话变量，不动 {@code autoCommit}：在事务内把 autoCommit 从 false 改回 true
     * 会隐式提交业务事务，那比锁超时严重得多。
     * </p>
     *
     * <p>
     * 会话变量会跟着连接回到连接池，所以改之前必须记下原值、退出时还原
     * （见 {@link #readLockWaitTimeout} / {@link #restoreLockWaitTimeout}）；
     * 否则 j7 其它批量出库、对账业务复用这条连接时会被永久压成 3 秒。
     * </p>
     */
    private void applyLockWaitTimeout(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SET SESSION innodb_lock_wait_timeout = ?")) {
            ps.setInt(1, Math.max(1, LOCK_WAIT_TIMEOUT_MS / 1000));
            ps.execute();
        }
    }

    /** 读当前会话的锁等待超时原值；读不到就返回 {@code null}，后续也就无从还原。 */
    private Integer readLockWaitTimeout(Connection conn) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT @@SESSION.innodb_lock_wait_timeout");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : null;
        } catch (SQLException e) {
            log.warn("读取 innodb_lock_wait_timeout 失败，本次将不还原会话变量：{}", e.getMessage());
            return null;
        }
    }

    private void restoreLockWaitTimeout(Connection conn, Integer originalTimeout) {
        if (originalTimeout == null) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("SET SESSION innodb_lock_wait_timeout = ?")) {
            ps.setInt(1, originalTimeout);
            ps.execute();
        } catch (SQLException e) {
            // 连接已断或已被池回收时无处可还；下次取到的物理连接仍是旧值，只能记日志
            log.warn("还原 innodb_lock_wait_timeout={} 失败：{}", originalTimeout, e.getMessage());
        }
    }

    private S2DockException translate(SQLException e, List<DockKey> keys) {
        if (DockKeyResolver.isMissingTable(e)) {
            return S2DockException.unavailable("DOCK_ANCHOR_UNAVAILABLE",
                    "月台锁锚表 wm_dock_lock_anchor 不存在，请先执行 migrate_s2_a0_dock_lock.sql");
        }
        if (e.getErrorCode() == 1205) {
            return S2DockException.conflict("DOCK_LOCK_BUSY",
                    "等待月台锁超时，稍后重试：" + keys);
        }
        if (e.getErrorCode() == 1213) {
            return S2DockException.conflict("DOCK_LOCK_DEADLOCK",
                    "月台锁出现死锁已被回滚，请重试（锁序必须升序）：" + keys);
        }
        return S2DockException.unavailable("DOCK_ANCHOR_UNAVAILABLE",
                "月台锁锚失败：" + e.getMessage());
    }
}
