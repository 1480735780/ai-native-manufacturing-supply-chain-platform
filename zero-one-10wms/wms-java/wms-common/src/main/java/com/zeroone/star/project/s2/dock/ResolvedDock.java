package com.zeroone.star.project.s2.dock;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * <p>
 * 月台归一的完整结果：一把 canonical 锁键，加上这个月台在主数据里的<b>全部写法</b>。
 * </p>
 *
 * <p>
 * 为什么要把别名带出来：锁键必须唯一（同一月台只能有一把锁），但历史落库的
 * {@code wm_plat_io.plat_id} 可能是 {@code ba_platform.id}（{@code P01}）也可能是
 * {@code platform_code}（{@code PT01}）。如果压台检查只用「本次入参 + canonical」去查，
 * 那么「库里存量写 {@code PT01}、新请求传 {@code P01}」就会漏查，同一个物理月台被双占。
 * 把别名集合从解析器一路带到检查器，才能两种写法都查全。
 * </p>
 *
 * <p>
 * 这里刻意写成普通 final 类而不是 {@code record}：wms-common 的编译目标是 Java 8
 * （{@code -source 8}），record 要 16 才支持，会直接编译失败。
 * </p>
 *
 * @author S2-A0
 */
public final class ResolvedDock {

    private final DockKey key;
    private final Set<String> aliases;

    public ResolvedDock(DockKey key, Set<String> aliases) {
        this.key = Objects.requireNonNull(key, "key 不能为空");
        Set<String> copy = new LinkedHashSet<>();
        // canonical 放最前：调用方传进来的是 Set，迭代顺序不稳定，
        // 若按入参顺序摆别名，同一个入参在不同 JVM 上会得到不同的告警文案与不同的断言顺序
        copy.add(key.canonicalDockId());
        if (aliases != null) {
            for (String alias : aliases) {
                if (alias != null && !alias.trim().isEmpty()) {
                    copy.add(alias.trim());
                }
            }
        }
        this.aliases = Collections.unmodifiableSet(copy);
    }

    public DockKey key() {
        return key;
    }

    public Set<String> aliases() {
        return aliases;
    }

    public String canonicalDockId() {
        return key.canonicalDockId();
    }

    public Collection<String> aliasList() {
        return aliases;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ResolvedDock)) {
            return false;
        }
        ResolvedDock that = (ResolvedDock) o;
        return key.equals(that.key) && aliases.equals(that.aliases);
    }

    @Override
    public int hashCode() {
        return Objects.hash(key, aliases);
    }

    @Override
    public String toString() {
        return "ResolvedDock{key=" + key + ", aliases=" + aliases + '}';
    }
}
