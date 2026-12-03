package com.zeroone.star.outgoodsmanage.s2.dock;

import com.zeroone.star.outgoodsmanage.config.ComponentInit;
import com.zeroone.star.outgoodsmanage.service.impl.WmPlatIoServiceImpl;
import com.zeroone.star.project.s2.dock.DockKeyResolver;
import com.zeroone.star.project.s2.dock.DockLockAnchorGuard;
import com.zeroone.star.project.s2.dock.DockOverlapGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.stereotype.Component;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A0 装配回归（离线，不连库、不起容器）。
 *
 * <p>
 * 这组断言存在的原因是一次真实的启动事故：{@code WmPlatIoServiceImpl} 的构造器要注入
 * 三个 dock 组件，而 j7 的 {@code ComponentInit} 只扫描了 {@code ...project.s1}，
 * 漏掉 {@code ...project.s2}。真库 IT 全部手工 {@code new} 出组件，容器没起来，
 * 于是 18 个用例全绿、服务一启动就 {@code NoSuchBeanDefinitionException}。
 * </p>
 *
 * <p>
 * 所以这里检查的是「扫描范围确实覆盖了这三个类」和「服务确实依赖这三个类」两件事，
 * 两者同时成立，漏扫描才会被这条断言抓住。
 * </p>
 */
class S2DockWiringTest {

    private static final String REQUIRED_BASE_PACKAGE = "com.zeroone.star.project.s2";

    @Test
    @DisplayName("ComponentInit 的组件扫描包含 S2 包")
    void componentInitScansS2Package() {
        ComponentScan scan = ComponentInit.class.getAnnotation(ComponentScan.class);
        assertNotNull(scan, "ComponentInit 必须带 @ComponentScan");
        List<String> bases = Arrays.asList(scan.value());
        assertTrue(bases.contains(REQUIRED_BASE_PACKAGE),
                "ComponentInit 漏扫 " + REQUIRED_BASE_PACKAGE + "，实际扫描：" + bases);
        assertEquals(1, bases.stream().filter(REQUIRED_BASE_PACKAGE::equals).count(),
                "重复扫描同一包会让同名 bean 定义冲突，只能出现一次");
    }

    @Test
    @DisplayName("三个 dock 组件都带 @Component 且包名落在扫描范围内")
    void dockComponentsFallInsideScan() {
        ComponentScan scan = ComponentInit.class.getAnnotation(ComponentScan.class);
        List<String> bases = Arrays.asList(scan.value());
        for (Class<?> type : List.of(DockKeyResolver.class, DockLockAnchorGuard.class, DockOverlapGuard.class)) {
            assertNotNull(type.getAnnotation(Component.class), type.getName() + " 缺少 @Component");
            assertTrue(isCovered(type.getName(), bases),
                    type.getName() + " 的包不在 ComponentInit 扫描范围内，容器里不会有这个 bean");
            assertTrue(Modifier.isPublic(type.getModifiers()), type.getName() + " 必须是 public，否则跨模块扫不到");
        }
    }

    @Test
    @DisplayName("WmPlatIoServiceImpl 构造器恰好依赖这三个组件")
    void serviceConstructorNeedsThoseComponents() {
        Constructor<?>[] constructors = WmPlatIoServiceImpl.class.getDeclaredConstructors();
        assertEquals(1, constructors.length, "服务只应有一个构造器，避免注入路径分叉");
        Set<Class<?>> parameterTypes = new LinkedHashSet<>(Arrays.asList(constructors[0].getParameterTypes()));
        assertEquals(Set.of(DockKeyResolver.class, DockLockAnchorGuard.class, DockOverlapGuard.class),
                parameterTypes,
                "构造器依赖变了就要同步改 ComponentInit 的扫描范围与本测试");
    }

    private static boolean isCovered(String className, List<String> bases) {
        for (String base : bases) {
            if (className.equals(base) || className.startsWith(base + ".")) {
                return true;
            }
        }
        return false;
    }
}
