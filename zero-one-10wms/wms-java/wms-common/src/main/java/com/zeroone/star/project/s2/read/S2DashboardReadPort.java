package com.zeroone.star.project.s2.read;

import com.zeroone.star.project.constant.j1.dashboard.GoodsRedisKeyConstant;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <p>
 * 描述：S2 读口登记表。把「首页货物待办 / 上架下架统计」的每个读端点与它背后的
 * Redis 缓存键显式登记在一处，供缓存失效逻辑与静态审计共用。
 * </p>
 *
 * <p>
 * 为什么需要这张表：这些读端点的值由「收货 / 上架 / 下架」写口改变，但缓存只在
 * 每日 00:01 的定时任务里统一删除重算（见 j1 {@code ScheduledTasks}），写口当天
 * 不做失效，于是用户在上架后最多会看到 24 小时前的旧数字。S2-M0a 的验收口径
 * 是「7 读口净余量与 Redis 失效」，本表就是失效逻辑的唯一事实源。
 * </p>
 *
 * <p>
 * <b>关于「7」的口径差异</b>：设计文档写的是 7 个读口，但按代码枚举，j1 首页
 * 货物相关的读端点共 <b>8</b> 个（4 个待办 + 4 个上架下架统计），另有 1 个费用
 * 统计读端点不属于上架域。本表如实登记 9 个，其中 {@link #goodsPorts()} 返回的
 * 8 个是上架写口必须失效的集合；多失效一个键的代价只是一次缓存回源，漏失效
 * 才会让用户看到旧净余量，因此失效集合取并集，口径差异留给业务签署时确认。
 * </p>
 *
 * @author S2-M0a
 */
public enum S2DashboardReadPort {

    /** 待收货件数。收货写口改变它，上架写口不改变。 */
    AWAITING_RECEIPT("AWAITING_RECEIPT", "/dashboard/query-pend-receipt",
            GoodsRedisKeyConstant.GOODS_AWAITING_RECEIPT, Kind.PENDING_TODO, false),

    /** 待上架件数：上架写口直接减少它，是「净余量」的主读口。 */
    AWAITING_UP("AWAITING_UP", "/dashboard/query-pend-to-up",
            GoodsRedisKeyConstant.GOODS_AWAITING_UP, Kind.PENDING_TODO, false),

    /** 待拣货件数。 */
    AWAITING_PICKING("AWAITING_PICKING", "/dashboard/query-pend-pick",
            GoodsRedisKeyConstant.GOODS_AWAITING_PICKING, Kind.PENDING_TODO, false),

    /** 拣货中件数。 */
    PICKING_IN_PROGRESS("PICKING_IN_PROGRESS", "/dashboard/query-cur-pick",
            GoodsRedisKeyConstant.GOODS_PICKING_IN_PROGRESS, Kind.PENDING_TODO, false),

    /** 上架数量 Top6。 */
    TOTAL_UP("TOTAL_UP", "/dashboard/query-goods-to-up",
            GoodsRedisKeyConstant.TOTAL_GOODS_UP, Kind.GOODS_STAT, true),

    /** 下架数量 Top6。 */
    TOTAL_DOWN("TOTAL_DOWN", "/dashboard/query-goods-to-down",
            GoodsRedisKeyConstant.TOTAL_GOODS_DOWN, Kind.GOODS_STAT, true),

    /** 近七天上架数量。 */
    UP_IN_RECENT_DAYS("UP_IN_RECENT_DAYS", "/dashboard/query-goods-to-up-in-recent-days",
            GoodsRedisKeyConstant.GOODS_UP_IN_RECENT_DAYS, Kind.GOODS_STAT, true),

    /** 近七天下架数量。 */
    DOWN_IN_RECENT_DAYS("DOWN_IN_RECENT_DAYS", "/dashboard/query-goods-to-down-in-recent-days",
            GoodsRedisKeyConstant.GOODS_DOWN_IN_RECENT_DAYS, Kind.GOODS_STAT, true),

    /** 近七日每天费用合计。费用口径，不属于上架域，失效集合不包含它。 */
    ONE_DAY_COST("ONE_DAY_COST", "/dashboard/query-one-day-total-cost-statistics",
            GoodsRedisKeyConstant.ONE_DAY_TOTAL_COST, Kind.COST_STAT, true);

    /** 读口类别。 */
    public enum Kind {
        /** 货物待办计数。 */
        PENDING_TODO,
        /** 上架 / 下架数量统计。 */
        GOODS_STAT,
        /** 费用统计。 */
        COST_STAT
    }

    private final String code;
    private final String endpoint;
    private final String redisKey;
    private final Kind kind;
    private final boolean warmedByMidnightCron;

    S2DashboardReadPort(String code, String endpoint, String redisKey, Kind kind,
                        boolean warmedByMidnightCron) {
        this.code = code;
        this.endpoint = endpoint;
        this.redisKey = redisKey;
        this.kind = kind;
        this.warmedByMidnightCron = warmedByMidnightCron;
    }

    /** 读口短码，用于日志与用例断言。 */
    public String code() {
        return code;
    }

    /** 网关路径。 */
    public String endpoint() {
        return endpoint;
    }

    /** 背后的 Redis 键。 */
    public String redisKey() {
        return redisKey;
    }

    /** 类别。 */
    public Kind kind() {
        return kind;
    }

    /**
     * 是否被 j1 每日 00:01 的定时任务删除并重新预热。
     *
     * <p>
     * 该值为 {@code false} 的读口只会靠各自的 TTL 自然过期，没有兜底刷新，
     * 所以写口必须主动失效，否则数字会一直停在旧值。
     * </p>
     */
    public boolean warmedByMidnightCron() {
        return warmedByMidnightCron;
    }

    /** 按短码查找，找不到返回 {@code null}。 */
    public static S2DashboardReadPort byCode(String code) {
        for (S2DashboardReadPort port : values()) {
            if (port.code.equals(code)) {
                return port;
            }
        }
        return null;
    }

    /** 上架 / 下架域的全部读口（8 个，不含费用统计）。 */
    public static List<S2DashboardReadPort> goodsPorts() {
        List<S2DashboardReadPort> ports = new ArrayList<>();
        for (S2DashboardReadPort port : values()) {
            if (port.kind != Kind.COST_STAT) {
                ports.add(port);
            }
        }
        return Collections.unmodifiableList(ports);
    }

    /** 货物待办读口（4 个）。 */
    public static List<S2DashboardReadPort> pendingPorts() {
        List<S2DashboardReadPort> ports = new ArrayList<>();
        for (S2DashboardReadPort port : values()) {
            if (port.kind == Kind.PENDING_TODO) {
                ports.add(port);
            }
        }
        return Collections.unmodifiableList(ports);
    }

    /** 上架写口成功后需要失效的全部 Redis 键（8 个，去重后保持声明顺序）。 */
    public static List<String> evictionKeys() {
        List<String> keys = new ArrayList<>();
        for (S2DashboardReadPort port : goodsPorts()) {
            if (!keys.contains(port.redisKey)) {
                keys.add(port.redisKey);
            }
        }
        return Collections.unmodifiableList(keys);
    }
}
