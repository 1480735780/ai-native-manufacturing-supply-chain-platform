package com.zeroone.star.outgoodsmanage.s2.dock;

import com.zeroone.star.outgoodsmanage.entity.WmPlatIo;
import com.zeroone.star.outgoodsmanage.mapper.WmPlatIoMapper;
import com.zeroone.star.outgoodsmanage.service.impl.WmPlatIoServiceImpl;
import com.zeroone.star.project.dto.j7.outbound.WmPlatIoDTO;
import com.zeroone.star.project.s2.dock.DockKey;
import com.zeroone.star.project.s2.dock.DockKeyResolver;
import com.zeroone.star.project.s2.dock.DockLockAnchorGuard;
import com.zeroone.star.project.s2.dock.DockOverlapGuard;
import com.zeroone.star.project.s2.dock.ResolvedDock;
import com.zeroone.star.project.s2.dock.S2DockException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 月台计划服务的加锁/压台编排（离线单元测试）。
 *
 * <p>
 * 真库 IT 验证的是「锚行真的互斥」「压台真的按别名拦得住」，这里补的是另一层：
 * 服务在 add/update 两条路径上**该不该**加锁、加几把、什么情况下故意跳过压台。
 * 这些分支用真库很难摆出来（要造两条未释放脏数据、要让旧月台先被停用），
 * 但它们恰好是评审指出的缺陷 3 所在，所以单独用假件覆盖。
 * </p>
 */
class WmPlatIoServiceImplDockTest {

    private FakeResolver resolver;
    private FakeGuard guard;
    private FakeOverlap overlap;
    private WmPlatIoMapper mapper;
    private final AtomicBoolean inserted = new AtomicBoolean(false);
    private final AtomicBoolean updated = new AtomicBoolean(false);
    private WmPlatIo existing;
    private WmPlatIoServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        inserted.set(false);
        updated.set(false);
        existing = null;
        resolver = new FakeResolver();
        // 默认主数据：两个在用月台，各带 id 与 platform_code 两种写法
        resolver.table.put("P01", new ResolvedDock(DockKey.of("P01"), Set.of("P01", "PT01")));
        resolver.table.put("PT01", new ResolvedDock(DockKey.of("P01"), Set.of("P01", "PT01")));
        resolver.table.put("P02", new ResolvedDock(DockKey.of("P02"), Set.of("P02", "PT02")));
        resolver.table.put("PT02", new ResolvedDock(DockKey.of("P02"), Set.of("P02", "PT02")));
        guard = new FakeGuard();
        overlap = new FakeOverlap();
        mapper = fakeMapper();
        service = new WmPlatIoServiceImpl(resolver, guard, overlap);
        // ServiceImpl 的 baseMapper 是 protected 字段，没有 setter，只能反射塞进去
        Field field = WmPlatIoServiceImpl.class.getSuperclass().getDeclaredField("baseMapper");
        field.setAccessible(true);
        field.set(service, mapper);
    }

    // ------------------------------------------------------------------ add

    @Test
    @DisplayName("新增：先归一成标准 id 再加锁，压台查的是全部别名")
    void addNormalisesThenLocks() {
        resolver.table.put("PT02", new ResolvedDock(DockKey.of("P02"), Set.of("PT02", "P02")));
        WmPlatIoDTO dto = request("D1", "PT02");

        service.addPlatIo(dto);

        assertEquals("P02", dto.getPlatId(), "落库前必须已改写成 ba_platform.id");
        assertEquals(1, guard.calls.size());
        assertEquals(List.of(DockKey.of("P02")), guard.calls.get(0));
        assertEquals(1, overlap.seen.size(), "新增必须查压台");
        assertEquals(List.of("P02", "PT02"), new ArrayList<>(overlap.seen.get(0).aliases()),
                "canonical 必须排在最前，其余别名顺序不随入参 Set 的迭代顺序漂移");
        assertTrue(inserted.get(), "校验通过后应写库");
    }

    @Test
    @DisplayName("新增：压台冲突时直接抛出，不写库")
    void addStopsWhenOccupied() {
        resolver.table.put("P01", new ResolvedDock(DockKey.of("P01"), Set.of("P01", "PT01")));
        overlap.failure = S2DockException.conflict("DOCK_OCCUPIED", "月台 P01 已被 io-open 占用");

        S2DockException ex = assertThrows(S2DockException.class,
                () -> service.addPlatIo(request("D2", "P01")));

        assertEquals("DOCK_OCCUPIED", ex.errorCode());
        assertFalse(inserted.get(), "冲突时不能落库");
        assertTrue(guard.calls.size() == 1, "锁已经拿了，但后面必须回滚");
    }

    @Test
    @DisplayName("新增：月台为空直接拒绝，不进入加锁")
    void addRejectsBlankDock() {
        WmPlatIoDTO dto = request("D3", "   ");
        assertThrows(IllegalArgumentException.class, () -> service.addPlatIo(dto));
        assertTrue(guard.calls.isEmpty());
    }

    // ------------------------------------------------------------------ update

    @Test
    @DisplayName("改单：办理离场（写 out_data）不查压台，否则脏数据会让月台永远清不掉")
    void updateOnDepartureSkipsOverlap() {
        existing = row("io-1", "P01");
        WmPlatIoDTO dto = new WmPlatIoDTO();
        dto.setId("io-1");
        dto.setOutData(LocalDateTime.of(2026, 12, 3, 12, 0));

        service.updatePlatIo(dto);

        assertTrue(updated.get());
        assertTrue(overlap.seen.isEmpty(), "释放动作不能被压台挡住");
        assertEquals(1, guard.calls.size(), "仍然要拿锁，避免与并发换台交叉");
    }

    @Test
    @DisplayName("改单：换月台时旧月台与新月台一起加锁")
    void updateOnSwitchLocksBothDocks() {
        existing = row("io-2", "P01");
        resolver.table.put("P01", new ResolvedDock(DockKey.of("P01"), Set.of("P01", "PT01")));
        resolver.table.put("P02", new ResolvedDock(DockKey.of("P02"), Set.of("P02", "PT02")));
        WmPlatIoDTO dto = new WmPlatIoDTO();
        dto.setId("io-2");
        dto.setPlatId("P02");

        service.updatePlatIo(dto);

        assertEquals(1, guard.calls.size());
        assertEquals(Set.of(DockKey.of("P01"), DockKey.of("P02")), new LinkedHashSet<>(guard.calls.get(0)),
                "换台必须同时锁旧月台，否则反向换台可以交叉双占");
        assertEquals("P02", dto.getPlatId());
        assertEquals(1, overlap.seen.size());
        assertEquals("io-2", overlap.excludes.get(0), "压台要排除自身");
    }

    @Test
    @DisplayName("改单：旧月台已从主数据删除时降级放行，只锁新月台")
    void updateToleratesRemovedOldDock() {
        existing = row("io-3", "P09");
        resolver.unavailable.add("P09");
        resolver.table.put("P02", new ResolvedDock(DockKey.of("P02"), Set.of("P02")));
        WmPlatIoDTO dto = new WmPlatIoDTO();
        dto.setId("io-3");
        dto.setPlatId("P02");

        service.updatePlatIo(dto);

        assertTrue(updated.get(), "旧月台不存在不应阻断换台");
        assertEquals(List.of(DockKey.of("P02")), guard.calls.get(0));
    }

    @Test
    @DisplayName("改单：两边都没有月台时只更新其余字段，不碰锁")
    void updateWithoutDockOnlyTouchesMetadata() {
        existing = row("io-4", null);
        WmPlatIoDTO dto = new WmPlatIoDTO();
        dto.setId("io-4");
        dto.setPlatBeizhu("改备注");

        service.updatePlatIo(dto);

        assertTrue(updated.get());
        assertTrue(guard.calls.isEmpty(), "没有键可锁");
        assertTrue(overlap.seen.isEmpty());
    }

    @Test
    @DisplayName("改单：单据不存在时报错，不进入加锁")
    void updateRejectsMissingRow() {
        WmPlatIoDTO dto = new WmPlatIoDTO();
        dto.setId("io-404");
        assertThrows(IllegalArgumentException.class, () -> service.updatePlatIo(dto));
        assertTrue(guard.calls.isEmpty());
    }

    // ------------------------------------------------------------------ 假件

    private WmPlatIoDTO request(String docId, String platId) {
        WmPlatIoDTO dto = new WmPlatIoDTO();
        dto.setCarno("京A00001");
        dto.setDocId(docId);
        dto.setPlatId(platId);
        return dto;
    }

    private static WmPlatIo row(String id, String platId) {
        WmPlatIo row = new WmPlatIo();
        row.setId(id);
        row.setPlatId(platId);
        row.setDocId("DOC-" + id);
        return row;
    }

    private WmPlatIoMapper fakeMapper() {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "selectById":
                    return existing;
                case "insert":
                    inserted.set(true);
                    return 1;
                case "updateById":
                    updated.set(true);
                    return 1;
                case "selectCount":
                    // selectCount 的返回类型随 MyBatis-Plus 版本变过（Integer / Long），按声明类型给值
                    return method.getReturnType() == Long.class ? (Object) 0L : (Object) 0;
                case "toString":
                    return "FakeWmPlatIoMapper";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        };
        return (WmPlatIoMapper) Proxy.newProxyInstance(
                WmPlatIoMapper.class.getClassLoader(),
                new Class<?>[]{WmPlatIoMapper.class},
                handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0D;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        return 0;
    }

    private static final class FakeResolver extends DockKeyResolver {
        private final Map<String, ResolvedDock> table = new HashMap<>();
        private final Set<String> unavailable = new HashSet<>();

        private FakeResolver() {
            super(null);
        }

        @Override
        public ResolvedDock resolveWithAliases(String rawPlatId) {
            ResolvedDock dock = table.get(rawPlatId);
            if (dock == null) {
                throw S2DockException.badRequest("DOCK_KEY_UNKNOWN", "未知月台 " + rawPlatId);
            }
            return dock;
        }

        @Override
        public DockKey resolve(String rawPlatId) {
            if (unavailable.contains(rawPlatId)) {
                throw S2DockException.unavailable("DOCK_MASTER_UNAVAILABLE", "主数据不可用");
            }
            return resolveWithAliases(rawPlatId).key();
        }
    }

    private static final class FakeGuard extends DockLockAnchorGuard {
        private final List<List<DockKey>> calls = new ArrayList<>();

        private FakeGuard() {
            super(null);
        }

        @Override
        public Map<DockKey, Long> lockAll(Collection<DockKey> keys) {
            calls.add(new ArrayList<>(keys));
            Map<DockKey, Long> versions = new LinkedHashMap<>();
            for (DockKey key : keys) {
                versions.put(key, 1L);
            }
            return versions;
        }
    }

    private static final class FakeOverlap extends DockOverlapGuard {
        private final List<ResolvedDock> seen = new ArrayList<>();
        private final List<String> excludes = new ArrayList<>();
        private S2DockException failure;

        private FakeOverlap() {
            super(null);
        }

        @Override
        public void assertNoOpenOccupancy(ResolvedDock dock, String excludePlatIoId) {
            seen.add(dock);
            excludes.add(excludePlatIoId);
            if (failure != null) {
                throw failure;
            }
        }
    }
}
