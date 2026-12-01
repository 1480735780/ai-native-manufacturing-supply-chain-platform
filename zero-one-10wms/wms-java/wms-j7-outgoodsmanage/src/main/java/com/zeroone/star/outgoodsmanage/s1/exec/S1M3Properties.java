package com.zeroone.star.outgoodsmanage.s1.exec;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * <p>
 * 描述：S1 M3 写动作开关（{@code s1.m3.*}），默认<b>关闭</b>
 * </p>
 *
 * <p>
 * 为什么默认 {@code writeEnabled = false}：设计文档 §5 明确 M3「逐动作安全评审切 live」
 * 目前是 🔴 未放行，写动作按动作级独立控 {@code disabled | dry_run | live}（D8，默认 dry_run）。
 * 端点必须可调用、可被协议测试打穿、可被演练，但<b>默认不写任何业务表</b>。
 * 只有做过逐动作安全评审、并把本开关显式打开，才会真的落库——
 * 而开关一旦是 true，写的就是 {@code s1_outsource_dispatch}（本侧新表，不动 C++ 计费），
 * 补偿就是把状态置 CANCELLED，可逆。
 * </p>
 *
 * <p>
 * 上界字段（{@code maxHeadcount} 等）不是装饰：一个错误的 headcount（例如 8000 人）
 * 会直接把预估费用放大成六位数，而这条记录会进计费对账。上界必须由配置给死，
 * 不能只靠调用方自觉。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
@ConfigurationProperties(prefix = "s1.m3")
public class S1M3Properties {

    /**
     * 是否真的写业务主表。默认 false ⇒ 端点走 dry_run 分支：鉴权、验签、幂等门闩全部照走，
     * 但 {@code s1_outsource_dispatch} 一行不写。
     */
    private boolean writeEnabled = false;

    /** 单次外包人数上限。 */
    private int maxHeadcount = 200;

    /** 单次外包时长上限（小时）。 */
    private BigDecimal maxDurationHours = new BigDecimal("12.00");

    /** 单价上限（元/人时）。 */
    private BigDecimal maxUnitPrice = new BigDecimal("500.00");

    public boolean isWriteEnabled() {
        return writeEnabled;
    }

    public void setWriteEnabled(boolean writeEnabled) {
        this.writeEnabled = writeEnabled;
    }

    public int getMaxHeadcount() {
        return maxHeadcount;
    }

    public void setMaxHeadcount(int maxHeadcount) {
        this.maxHeadcount = maxHeadcount;
    }

    public BigDecimal getMaxDurationHours() {
        return maxDurationHours;
    }

    public void setMaxDurationHours(BigDecimal maxDurationHours) {
        this.maxDurationHours = maxDurationHours;
    }

    public BigDecimal getMaxUnitPrice() {
        return maxUnitPrice;
    }

    public void setMaxUnitPrice(BigDecimal maxUnitPrice) {
        this.maxUnitPrice = maxUnitPrice;
    }
}
