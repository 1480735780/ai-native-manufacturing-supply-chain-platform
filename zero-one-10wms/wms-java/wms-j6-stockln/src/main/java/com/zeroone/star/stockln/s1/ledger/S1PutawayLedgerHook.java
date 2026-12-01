package com.zeroone.star.stockln.s1.ledger;

import cn.hutool.core.util.StrUtil;
import com.zeroone.star.stockln.entity.WmToUpGoods;
import com.zeroone.star.project.s1.ledger.S1LedgerService;
import com.zeroone.star.project.s1.ledger.S1LedgerProperties;
import com.zeroone.star.project.s1.ledger.S1LedgerCommand;
import com.zeroone.star.project.s1.ledger.S1LedgerOp;
import com.zeroone.star.project.s1.ledger.S1LedgerViolationException;
import com.zeroone.star.project.s1.ledger.S1LedgerDisabledException;
import com.zeroone.star.project.s1.ledger.S1LedgerPosting;
import com.zeroone.star.project.s1.ledger.S1LotKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * <p>
 * 描述：上架（PUTAWAY）钩子——把 {@code wm_to_up_goods} 的一行翻译成一条账本命令。
 * </p>
 *
 * <p>
 * 这是 M2 接入的第一条真实业务路径（D2 / 附录 F 的 W1-PUTAWAY 落点：
 * {@code ToShelvesServiceImpl.batchShelf} 里 {@code wmToUpGoodsMapper.insert(up)} 之后、
 * 把 {@code wm_in_qm_i.bin_sta} 置 {@code Y} 之前，同一个事务内调用）。
 * </p>
 *
 * <p>
 * 三条约定：
 * </p>
 * <ol>
 *     <li><b>开关关闭时静默跳过</b>：{@link S1LedgerService#post} 抛
 *     {@link S1LedgerDisabledException} 说明账本没开，这是预期状态，记 debug 日志即可——</li>
 *     <li><b>口径违规必须让业务事务失败</b>：其它异常（单位缺失、数量非法、余额算不平）
 *     一律向上抛，让"上架"这一步连同账本一起回滚。账记不上就不许业务状态前进。</li>
 *     <li><b>幂等键 = {@code UP:<wm_to_up_goods.id>}</b>：一条上架明细只记一次账，
 *     重放不二次加量。</li>
 * </ol>
 *
 * <p>
 * 8 列主键的取值口径（与 {@link S1LotKey} 的 javadoc 对齐）：
 * {@code location_code <- kuWeiBianMa}、{@code pallet_id <- binId}、
 * {@code goods_batch <- goodsBatch}、{@code pro_data <- goodsProData}、
 * 单位取 {@code base_unit}（缺失时退 {@code goodsUnit}）、
 * 数量取 {@code baseGoodscount}（缺失时退 {@code goodsQua}），**一律按基本单位记**。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1PutawayLedgerHook {

    private static final Logger LOG = LoggerFactory.getLogger(S1PutawayLedgerHook.class);

    /** 幂等键前缀：一条上架明细只记一次账。 */
    static final String BIZ_KEY_PREFIX = "UP:";

    private final S1LedgerService ledgerService;
    private final S1LedgerProperties properties;

    public S1PutawayLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties) {
        this.ledgerService = ledgerService;
        this.properties = properties;
    }

    /**
     * 上架明细落库后记账。必须在业务事务内调用，否则回滚语义不成立。
     *
     * @param up 刚插入的 {@code wm_to_up_goods} 行
     */
    public void afterUpGoodsInserted(WmToUpGoods up) {
        S1LedgerCommand cmd = toCommand(up, properties.getWarehouse());
        try {
            ledgerService.post(cmd);
        } catch (S1LedgerDisabledException disabled) {
            LOG.debug("账本未开启，跳过上架记账：upGoodsId={}，原因：{}",
                    up == null ? null : up.getId(), disabled.getMessage());
        }
    }

    /**
     * 把上架明细翻译成 PUTAWAY 命令。抽成包内静态方法，便于不启动容器就能测映射口径。
     */
    static S1LedgerCommand toCommand(WmToUpGoods up, String warehouse) {
        if (up == null) {
            throw new S1LedgerViolationException("上架明细为空，无法记 PUTAWAY");
        }
        String upGoodsId = requireText(up.getId(), "wm_to_up_goods.id", null);
        String locationCode = requireText(up.getKuWeiBianMa(), "库位编码 ku_wei_bian_ma", upGoodsId);
        String cusCode = requireText(up.getCusCode(), "货主 cus_code", upGoodsId);
        String goodsId = requireText(up.getGoodsId(), "商品 goods_id", upGoodsId);

        String unit = StrUtil.isNotBlank(up.getBaseUnit()) ? up.getBaseUnit().trim() : up.getGoodsUnit();
        requireText(unit, "计量单位 base_unit/goods_unit", upGoodsId);

        String qtyText = StrUtil.isNotBlank(up.getBaseGoodscount())
                ? up.getBaseGoodscount() : up.getGoodsQua();
        requireText(qtyText, "数量 base_goodscount/goods_qua", upGoodsId);
        BigDecimal qty;
        try {
            qty = new BigDecimal(qtyText.trim());
        } catch (NumberFormatException ex) {
            throw new S1LedgerViolationException("上架数量不是合法数字：" + qtyText
                    + "，wm_to_up_goods.id=" + upGoodsId);
        }

        S1LotKey key = S1LotKey.builder()
                .warehouseCode(requireText(warehouse, "s1.ledger.warehouse", upGoodsId))
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(locationCode)
                .palletId(orEmpty(up.getBinId()))
                .cusCode(cusCode)
                .goodsId(goodsId)
                .goodsBatch(orEmpty(up.getGoodsBatch()))
                .proData(orEmpty(up.getGoodsProData()))
                .build();

        return S1LedgerCommand.builder()
                .op(S1LedgerOp.PUTAWAY)
                .key(key)
                .qty(qty)
                .baseUnit(unit.trim())
                .orderId(up.getOrderId())
                .operatorId(StrUtil.isNotBlank(up.getCreateBy()) ? up.getCreateBy() : null)
                .bizIdemKey(BIZ_KEY_PREFIX + upGoodsId)
                .build();
    }

    private static String requireText(String value, String field, String upGoodsId) {
        if (StrUtil.isBlank(value)) {
            throw new S1LedgerViolationException("上架记账缺少必需字段：" + field
                    + (upGoodsId == null ? "" : "，wm_to_up_goods.id=" + upGoodsId));
        }
        return value.trim();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
