package com.zeroone.star.project.s2.read;

import com.zeroone.star.project.constant.j1.dashboard.GoodsRedisKeyConstant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：首页读口登记表的契约测试。锁住「哪些读口要失效、哪些键属于上架域」，
 * 避免以后新增读端点时漏登记，或者把费用键误塞进上架失效集合。
 * </p>
 *
 * @author S2-M0a
 */
class S2DashboardReadPortTest {

    @Test
    @DisplayName("登记表覆盖 9 个读口，短码与 Redis 键都不重复")
    void registersNinePortsWithUniqueCodesAndKeys() {
        S2DashboardReadPort[] ports = S2DashboardReadPort.values();
        assertEquals(9, ports.length);

        Set<String> codes = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (S2DashboardReadPort port : ports) {
            assertTrue(codes.add(port.code()), "短码重复：" + port.code());
            assertTrue(keys.add(port.redisKey()), "Redis 键重复：" + port.redisKey());
            assertNotNull(port.kind());
        }
    }

    @Test
    @DisplayName("每个键都落在 DASHBOARD: 前缀下，每条路径都是 /dashboard/ 开头")
    void keysAndPathsFollowExistingConvention() {
        for (S2DashboardReadPort port : S2DashboardReadPort.values()) {
            assertTrue(port.redisKey().startsWith("DASHBOARD:"),
                    port.code() + " 的键不在 DASHBOARD: 前缀下：" + port.redisKey());
            assertTrue(port.endpoint().startsWith("/dashboard/"),
                    port.code() + " 的路径不在 /dashboard/ 下：" + port.endpoint());
        }
    }

    @Test
    @DisplayName("上架域 8 个读口、货物待办 4 个读口，费用统计不在上架域")
    void splitsGoodsPortsFromCostPorts() {
        List<S2DashboardReadPort> goods = S2DashboardReadPort.goodsPorts();
        List<S2DashboardReadPort> pending = S2DashboardReadPort.pendingPorts();
        assertEquals(8, goods.size());
        assertEquals(4, pending.size());
        for (S2DashboardReadPort port : goods) {
            assertFalse(port.kind() == S2DashboardReadPort.Kind.COST_STAT);
        }
        assertTrue(goods.contains(S2DashboardReadPort.AWAITING_UP));
        assertFalse(goods.contains(S2DashboardReadPort.ONE_DAY_COST));
    }

    @Test
    @DisplayName("失效集合是 8 个键，含待上架，不含费用")
    void evictionKeysCoverGoodsPortsOnly() {
        List<String> keys = S2DashboardReadPort.evictionKeys();
        assertEquals(8, keys.size());
        assertEquals(8, new HashSet<>(keys).size(), "失效集合出现重复键");
        assertTrue(keys.contains(GoodsRedisKeyConstant.GOODS_AWAITING_UP));
        assertTrue(keys.contains(GoodsRedisKeyConstant.TOTAL_GOODS_UP));
        assertTrue(keys.contains(GoodsRedisKeyConstant.GOODS_UP_IN_RECENT_DAYS));
        assertFalse(keys.contains(GoodsRedisKeyConstant.ONE_DAY_TOTAL_COST));
    }

    @Test
    @DisplayName("只有统计类读口被每日定时任务预热，货物待办四口靠 TTL 自然过期")
    void marksWhichPortsAreWarmedByMidnightCron() {
        for (S2DashboardReadPort port : S2DashboardReadPort.pendingPorts()) {
            assertFalse(port.warmedByMidnightCron(),
                    port.code() + " 不该被定时任务预热（任务只删 5 个统计键）");
        }
        assertTrue(S2DashboardReadPort.TOTAL_UP.warmedByMidnightCron());
        assertTrue(S2DashboardReadPort.UP_IN_RECENT_DAYS.warmedByMidnightCron());
        assertTrue(S2DashboardReadPort.ONE_DAY_COST.warmedByMidnightCron());
    }

    @Test
    @DisplayName("byCode 能取回登记项，未知短码返回 null")
    void looksUpByCode() {
        assertEquals(S2DashboardReadPort.AWAITING_UP, S2DashboardReadPort.byCode("AWAITING_UP"));
        assertNull(S2DashboardReadPort.byCode("NO_SUCH_PORT"));
    }
}
