package com.zeroone.star.stockln.s2.read;

import com.zeroone.star.project.s2.read.DashboardCacheEvictor;
import com.zeroone.star.project.s2.read.S2DashboardCacheEvictor;
import com.zeroone.star.stockln.config.ComponentInit;
import com.zeroone.star.stockln.service.impl.ToShelvesServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.stereotype.Component;

import java.lang.reflect.Field;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：S2 读口缓存失效链路的装配守护。j6 与 j7 踩过同一个坑——wms-common 里的
 * {@code @Component} 没有 {@code META-INF/spring.factories}，不显式扫描就注入不到，
 * 表现为「编译通过、启动即崩」。这条用例把这个配置项钉死。
 * </p>
 *
 * @author S2-M0a
 */
class S2ReadWiringTest {

    @Test
    @DisplayName("j6 的 ComponentInit 显式扫描 com.zeroone.star.project.s2")
    void componentInitScansS2Package() {
        ComponentScan scan = ComponentInit.class.getAnnotation(ComponentScan.class);
        assertNotNull(scan, "ComponentInit 缺少 @ComponentScan");
        assertTrue(Arrays.asList(scan.value()).contains("com.zeroone.star.project.s2"),
                "ComponentInit 未扫描 s2 包，S2DashboardCacheEvictor 注入不到：" + Arrays.toString(scan.value()));
    }

    @Test
    @DisplayName("失效器是 Spring 组件，上架服务确实持有它")
    void evictorIsComponentAndInjectedIntoShelfService() {
        assertNotNull(S2DashboardCacheEvictor.class.getAnnotation(Component.class),
                "S2DashboardCacheEvictor 未标注 @Component");

        Field field = null;
        for (Field candidate : ToShelvesServiceImpl.class.getDeclaredFields()) {
            if (DashboardCacheEvictor.class.isAssignableFrom(candidate.getType())) {
                field = candidate;
                break;
            }
        }
        assertNotNull(field, "ToShelvesServiceImpl 没有持有 DashboardCacheEvictor 字段，上架后不会失效缓存");
        assertNotNull(field.getAnnotation(javax.annotation.Resource.class),
                "该字段缺少 @Resource，Spring 不会注入");
    }
}
