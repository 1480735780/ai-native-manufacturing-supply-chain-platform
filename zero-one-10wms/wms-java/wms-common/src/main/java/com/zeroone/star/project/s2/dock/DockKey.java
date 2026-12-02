package com.zeroone.star.project.s2.dock;

import java.util.Objects;

/**
 * <p>
 * 月台锁键：{@code (warehouse_code, canonical_dock_id)}。
 * </p>
 *
 * <p>
 * 实现 {@link Comparable} 的目的不是排序展示，而是把 §3.3 要求的
 * 「多锚先去重、再按 {@code (warehouse_code, canonical_dock_id) ASC} 预排序」
 * 固化进类型本身——调用方拿不到无序集合就很难写反加锁顺序。
 * 比较与 {@link #equals(Object)} 语义一致，只比较两个键列，且**不做大小写折叠**。
 * 原因：建表脚本里 {@code wm_dock_lock_anchor} 的排序规则是 utf8mb4_0900_ai_ci
 * （比较时忽略大小写），而唯一性仍按字节判定；若 Java 侧悄悄把 {@code P01} 折成 {@code p01}，
 * 锁键就和库里锚行对不上，同一月台会被加两把不同的锁。因此这里只 trim，不做大小写归一。
 * </p>
 *
 * @author S2-A0
 */
public final class DockKey implements Comparable<DockKey> {

    /** 与 §2.4 表定义一致的默认仓。 */
    public static final String DEFAULT_WAREHOUSE = "W01";

    private final String warehouseCode;
    private final String canonicalDockId;

    public DockKey(String warehouseCode, String canonicalDockId) {
        String wh = warehouseCode == null ? "" : warehouseCode.trim();
        String dock = canonicalDockId == null ? "" : canonicalDockId.trim();
        if (dock.isEmpty()) {
            throw S2DockException.badRequest("DOCK_KEY_BLANK", "canonical_dock_id 为空，无法作为月台锁键");
        }
        this.warehouseCode = wh.isEmpty() ? DEFAULT_WAREHOUSE : wh;
        this.canonicalDockId = dock;
    }

    public static DockKey of(String canonicalDockId) {
        return new DockKey(DEFAULT_WAREHOUSE, canonicalDockId);
    }

    public String warehouseCode() {
        return warehouseCode;
    }

    public String canonicalDockId() {
        return canonicalDockId;
    }

    @Override
    public int compareTo(DockKey other) {
        int byWarehouse = this.warehouseCode.compareTo(other.warehouseCode);
        if (byWarehouse != 0) {
            return byWarehouse;
        }
        return this.canonicalDockId.compareTo(other.canonicalDockId);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DockKey)) {
            return false;
        }
        DockKey other = (DockKey) o;
        return warehouseCode.equals(other.warehouseCode) && canonicalDockId.equals(other.canonicalDockId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(warehouseCode, canonicalDockId);
    }

    @Override
    public String toString() {
        return warehouseCode + '|' + canonicalDockId;
    }
}
