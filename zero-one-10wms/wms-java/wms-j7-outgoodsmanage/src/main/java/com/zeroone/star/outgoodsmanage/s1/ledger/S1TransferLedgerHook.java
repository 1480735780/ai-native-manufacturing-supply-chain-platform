package com.zeroone.star.outgoodsmanage.s1.ledger;

import cn.hutool.core.util.StrUtil;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * <p>
 * 描述：下架作业的账本钩子 —— 一次下架同时落 {@code TRANSFER_OUT} 与 {@code TRANSFER_IN} 两条流水。
 * </p>
 *
 * <p>
 * 落点见 {@code harness/plans/M2-interface-contract-draft.md} §2.4：j7
 * {@code WmToDownGoodsServiceImpl:422}（单条 {@code modifyAdPick}）与 {@code :439}（批量
 * {@code modifyAdPickList}）共用跃迁钩子 {@code :461-519}（{@code appendDownPickEvents}）。
 * 本钩子就挂在那一个钩子里，两个入口自动同时覆盖。
 * </p>
 *
 * <p>
 * <b>为什么是两条流水而不是一条</b>：下架是仓内搬运，货从「在库」挪到「在途」，实物总量不变
 * （状态机不变量 I-2）。账本按 {@code storage_bucket} 分行，所以一次搬运必须写成
 * {@code ON_HAND} 侧减少 + {@code IN_TRANSIT} 侧增加。缺任何一侧都不能提交：只减不加会让实物凭空
 * 蒸发，只加不减会凭空造出库存。两条命令共用调用方的事务，第二条抛异常会连第一条一起回滚。
 * </p>
 *
 * <p>
 * <b>加锁顺序固定为 {@code ON_HAND} → {@code IN_TRANSIT}</b>（先 TRANSFER_OUT 后 TRANSFER_IN）。
 * 后续的 {@code TRANSFER_REVERT} / {@code DEDUCT} 若要同时碰两个桶，也必须沿用这个顺序，
 * 否则两条并发路径会以相反顺序抢同一对行而死锁。
 * </p>
 *
 * <p>
 * <b>数量口径</b>：只认 {@code wm_to_down_goods.base_goodscount}（基本单位数量），绝不拿
 * {@code goods_quaok} 记账。{@code goods_quaok} 是 {@code goods_unit}（可能是箱）口径的实际完成
 * 数量，而账本所有数量都必须是 {@code base_unit}；换算比例账本无从得知，也不允许反查业务表。
 * </p>
 *
 * <p>
 * <b>已知风险（必须在会签登记）</b>：{@code down_sta} 在本仓是无枚举约束的 {@code varchar(32)}，
 * 代码库里没有任何地方定义「下架完成」的字面量（既有事件钩子 {@code appendDownPickEvents} 的注释
 * 已明确拒绝猜这个词）。因此本钩子与既有事件钩子口径一致：**只认「作业结果发生了跃迁」，
 * 不认「已下架完成」**。跃迁即记账意味着若调用方在「下架中」阶段就先写了数量，账本会提前搬运。
 * 开关默认关闭，且 10.2 灰度顺序要求「期初回填 → 对账全绿 24h」之后才逐动作放行，故当前无影响；
 * 但 {@code down_sta} 白名单（Q2）落地后，这里应改为「命中完成态才记账」。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1TransferLedgerHook {

    private static final Logger LOG = LoggerFactory.getLogger(S1TransferLedgerHook.class);

    /**
     * 幂等键前缀。按 {@code M2-interface-contract-draft.md} §1 的统一格式
     * {@code <op_type>:<biz_table>:<biz_id>}，与 ALLOCATE 的 {@code ALLOCATE:wm_om_qm_i:<id>} 同构。
     * §2.4 写的 {@code TRANSFER_OUT:<down_id>} 是省略了表名的简写，这里以 §1 为准。
     */
    static final String OUT_BIZ_KEY_PREFIX = "TRANSFER_OUT:wm_to_down_goods:";

    static final String IN_BIZ_KEY_PREFIX = "TRANSFER_IN:wm_to_down_goods:";

    private final S1LedgerService ledgerService;

    private final S1LedgerProperties properties;

    public S1TransferLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties) {
        this.ledgerService = ledgerService;
        this.properties = properties;
    }

    /**
     * 下架作业结果跃迁后记一对搬运流水。
     *
     * @param row     加锁读出的下架明细（更新前快照，用于取 8 列主键与单位）
     * @param qtyText 跃迁后的基本单位数量（{@code base_goodscount}，未提交则沿用 before）
     * @param operatorId 操作人
     * @return 是否真的记了账（开关关闭、数量为 0、字段不全均返回 false）
     */
    public boolean afterDownPick(WmToDownGoods row, String qtyText, String operatorId) {
        if (row == null) {
            return false;
        }
        BigDecimal qty = parseQty(qtyText, row.getId());
        if (qty.signum() <= 0) {
            // 纯状态跃迁（数量没动）不是库存搬运，不动账本。
            LOG.debug("下架跃迁未携带正的基本单位数量，跳过账本搬运：downGoodsId={}，base_goodscount={}",
                    row.getId(), qtyText);
            return false;
        }
        String warehouse = properties.getWarehouse();
        S1LotKey onHandKey = lotKey(row, S1LedgerPosting.BUCKET_ON_HAND, warehouse);
        S1LotKey inTransitKey = lotKey(row, S1LedgerPosting.BUCKET_IN_TRANSIT, warehouse);
        try {
            // 先 ON_HAND 后 IN_TRANSIT：加锁顺序固定，见类注释。
            ledgerService.post(S1LedgerCommand.builder()
                    .op(S1LedgerOp.TRANSFER_OUT)
                    .key(onHandKey)
                    .qty(qty)
                    .baseUnit(requireText(row.getBaseUnit(), "base_unit", row.getId()))
                    .orderId(row.getOrderId())
                    .operatorId(StrUtil.trimToNull(operatorId))
                    .bizIdemKey(OUT_BIZ_KEY_PREFIX + row.getId())
                    .build());
            ledgerService.post(S1LedgerCommand.builder()
                    .op(S1LedgerOp.TRANSFER_IN)
                    .key(inTransitKey)
                    .qty(qty)
                    .baseUnit(requireText(row.getBaseUnit(), "base_unit", row.getId()))
                    .orderId(row.getOrderId())
                    .operatorId(StrUtil.trimToNull(operatorId))
                    .bizIdemKey(IN_BIZ_KEY_PREFIX + row.getId())
                    .build());
            return true;
        } catch (S1LedgerDisabledException disabled) {
            LOG.debug("账本未开启，跳过下架搬运记账：downGoodsId={}，原因：{}", row.getId(), disabled.getMessage());
            return false;
        }
    }

    /**
     * 按契约 §2.4 拼主键：{@code location_code ← wm_to_down_goods.ku_wei_bian_ma}、
     * {@code pallet_id ← wm_to_down_goods.bin_id_from}。
     *
     * <p>
     * 注意这里与 ALLOCATE 的口径不同：ALLOCATE 的 {@code pallet_id} 取的是
     * {@code wm_om_qm_i.tin_id}，下架明细取的是 {@code bin_id_from}。两者语义不同不能互相顶替。
     * </p>
     */
    static S1LotKey lotKey(WmToDownGoods row, String bucket, String warehouse) {
        return S1LotKey.builder()
                .warehouseCode(warehouse)
                .storageBucket(bucket)
                .locationCode(requireText(row.getKuWeiBianMa(), "ku_wei_bian_ma", row.getId()))
                .palletId(StrUtil.nullToEmpty(row.getBinIdFrom()))
                .cusCode(requireText(row.getCusCode(), "cus_code", row.getId()))
                .goodsId(requireText(row.getGoodsId(), "goods_id", row.getId()))
                .goodsBatch(StrUtil.nullToEmpty(row.getGoodsBatch()))
                .proData(StrUtil.nullToEmpty(row.getGoodsProData()))
                .build();
    }

    private static BigDecimal parseQty(String qtyText, String downGoodsId) {
        String text = StrUtil.trimToNull(qtyText);
        if (text == null) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            throw new S1LedgerViolationException(
                    "下架数量不是合法数字：" + qtyText + "，wm_to_down_goods.id=" + downGoodsId, ex);
        }
    }

    private static String requireText(String value, String field, String downGoodsId) {
        String text = StrUtil.trimToNull(value);
        if (text == null) {
            throw new S1LedgerViolationException(
                    "下架搬运记账缺少必需字段：" + field + "，wm_to_down_goods.id=" + downGoodsId);
        }
        return text;
    }
}
