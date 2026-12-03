package com.zeroone.star.stockln.s2.read;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.zeroone.star.project.dto.j6.stockln.ModifyShelvesDTO;
import com.zeroone.star.project.s2.read.DashboardCacheEvictor;
import com.zeroone.star.stockln.entity.ToShelves;
import com.zeroone.star.stockln.mapper.ToShelvesMapper;
import com.zeroone.star.stockln.service.impl.ToShelvesServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 描述：待上架（{@code wm_in_qm_i}）写入口的读口缓存失效接线用例。
 *
 * <p>F-117 把 F-116 的失效器接到待上架的其余写口（删除、改数量/批次、改储位、改生产日期）。
 * 这里用假 mapper + 假失效器验证「只有真正改了行才失效」——命中 0 行的写不产生缓存失效，
 * 避免每次空操作都把首页读口打穿。</p>
 *
 * <p>为什么用反射注入：{@code ServiceImpl} 的依赖由 Spring 按字段注入，离线用例不起容器，
 * 只能直接给同名字段赋值；字段名一旦重命名，本例会明确失败而不是静默通过。</p>
 */
class S2ShelvesEvictionTest {

    private ToShelvesMapper mapper;
    private DashboardCacheEvictor evictor;
    private ToShelvesServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        mapper = mock(ToShelvesMapper.class);
        evictor = mock(DashboardCacheEvictor.class);
        service = new ToShelvesServiceImpl();
        setField(service, "toShelvesMapper", mapper);
        setField(service, "s2DashboardCacheEvictor", evictor);
    }

    @Test
    @DisplayName("删除待上架行成功时失效一次")
    void deleteByIdEvictsWhenRowRemoved() {
        when(mapper.deleteById("t-1")).thenReturn(1);

        service.deleteById("t-1");

        verify(evictor, times(1)).evictAfterCommit();
    }

    @Test
    @DisplayName("删除命中 0 行时不失效")
    void deleteByIdKeepsCacheWhenNothingRemoved() {
        when(mapper.deleteById("t-404")).thenReturn(0);

        service.deleteById("t-404");

        verify(evictor, never()).evictAfterCommit();
    }

    @Test
    @DisplayName("改数量/批次成功后失效一次")
    void modifyShelvesInfoEvictsWhenUpdated() {
        ToShelves existing = new ToShelves();
        existing.setId("t-2");
        when(mapper.selectById("t-2")).thenReturn(existing);
        when(mapper.updateById(any(ToShelves.class))).thenReturn(1);

        ModifyShelvesDTO dto = new ModifyShelvesDTO();
        dto.setId("t-2");
        dto.setQmOkQuat("12");

        service.modifyShelvesInfo(dto);

        verify(evictor, times(1)).evictAfterCommit();
    }

    @Test
    @DisplayName("改数量未命中记录时不失效")
    void modifyShelvesInfoKeepsCacheWhenMissing() {
        when(mapper.selectById("t-404")).thenReturn(null);

        ModifyShelvesDTO dto = new ModifyShelvesDTO();
        dto.setId("t-404");

        service.modifyShelvesInfo(dto);

        verify(evictor, never()).evictAfterCommit();
    }

    @Test
    @DisplayName("批量改储位命中行时失效一次")
    void batchModifyBinEvictsWhenRowsUpdated() {
        when(mapper.update(isNull(), any(Wrapper.class))).thenReturn(2);

        service.batchModifyBin(Arrays.asList("t-1", "t-2"), "B-01");

        verify(evictor, times(1)).evictAfterCommit();
    }

    @Test
    @DisplayName("批量改生产日期命中 0 行时不失效")
    void batchModifyProductionDateKeepsCacheWhenNothingUpdated() {
        when(mapper.update(isNull(), any(Wrapper.class))).thenReturn(0);

        service.batchModifyProductionDate(Collections.singletonList("t-1"), "2027-01-01");

        verify(evictor, never()).evictAfterCommit();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
