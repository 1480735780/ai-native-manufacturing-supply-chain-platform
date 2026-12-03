package com.zeroone.star.outgoodsmanage.s2.read;

import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.outgoodsmanage.service.impl.WmToDownGoodsServiceImpl;
import com.zeroone.star.project.dto.j7.downgoods.DownGoodsDTO;
import com.zeroone.star.project.s2.read.DashboardCacheEvictor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 描述：下架（{@code wm_to_down_goods}）写入口的读口缓存失效接线用例。
 *
 * <p>F-117 把 F-116 的失效器接到下架的三个写口：改需求量、硬删下架行、删除下架任务。
 * 三者都会改变首页「下架统计 / 净余量」读数，但只有真正改了行才失效。</p>
 */
class S2DownGoodsEvictionTest {

    private WmToDownGoodsMapper mapper;
    private DashboardCacheEvictor evictor;
    private WmToDownGoodsServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        mapper = mock(WmToDownGoodsMapper.class);
        evictor = mock(DashboardCacheEvictor.class);
        service = new WmToDownGoodsServiceImpl();
        setField(service, "wmToDownGoodsMapper", mapper);
        setField(service, "s2DashboardCacheEvictor", evictor);
    }

    @Test
    @DisplayName("批量改下架需求量命中行时失效一次")
    void batchUpdateEvictsWhenRowsUpdated() {
        when(mapper.batchUpdateDownGoods(any())).thenReturn(2);

        service.batchUpdateDownGoods(Arrays.asList(new DownGoodsDTO(), new DownGoodsDTO()));

        verify(evictor, times(1)).evictAfterCommit();
    }

    @Test
    @DisplayName("批量改下架需求量命中 0 行时不失效")
    void batchUpdateKeepsCacheWhenNothingUpdated() {
        when(mapper.batchUpdateDownGoods(any())).thenReturn(0);

        service.batchUpdateDownGoods(Collections.singletonList(new DownGoodsDTO()));

        verify(evictor, never()).evictAfterCommit();
    }

    @Test
    @DisplayName("硬删下架行成功时失效一次")
    void downGoodsEvictsWhenRowsRemoved() {
        when(mapper.downGoods(any())).thenReturn(3);

        service.downGoods(Arrays.asList("d-1", "d-2", "d-3"));

        verify(evictor, times(1)).evictAfterCommit();
    }

    @Test
    @DisplayName("删除下架任务命中 0 行时不失效")
    void removeKeepsCacheWhenNothingDeleted() {
        when(mapper.deleteDownGoods(anyString())).thenReturn(0);

        service.removeDownGoods("d-404");

        verify(evictor, never()).evictAfterCommit();
    }

    @Test
    @DisplayName("删除下架任务成功时失效一次")
    void removeEvictsWhenRowDeleted() {
        when(mapper.deleteDownGoods("d-1")).thenReturn(1);

        service.removeDownGoods("d-1");

        verify(evictor, times(1)).evictAfterCommit();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
