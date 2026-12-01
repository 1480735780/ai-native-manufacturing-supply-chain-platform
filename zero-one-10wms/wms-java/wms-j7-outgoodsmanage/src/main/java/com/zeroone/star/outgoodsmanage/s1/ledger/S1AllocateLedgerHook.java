package com.zeroone.star.outgoodsmanage.s1.ledger;

import cn.hutool.core.util.StrUtil;
import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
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
 * 描述：分波次（ALLOCATE）钩子——把 {@code wm_om_qm_i} 的一行翻译成一条账本命令。
 * </p>
 *
 * <p>
 * 这是 M2 接入的第二条真实业务路径（附录 F 的 W1-ALLOCATE 落点：
 * {@code WmOmQmIServiceImpl.genWave} 里 {@code wmOmQmIMapper.waveGen(...)} 之后，
 * 同一个事务内调用）。分波次把任务行从「未分波次」{@code bin_sta='I'} 推到
 * 「已分波次 / 待下架」{@code bin_sta='N'}，这正是**占用生效**的时刻：
 * 实物还在货架上（{@code physical_qty} 不动），但它已经被出库单占住了
 * （{@code allocated_outbound_qty} 增加）。
 * </p>
 *
 * <p>
 * 三条约定（与 {@code S1PutawayLedgerHook} 保持一致）：
 * </p>
 * <ol>
 *     <li><b>开关关闭时静默跳过</b>：{@link S1LedgerService#post} 抛
 *     {@link S1LedgerDisabledException} 说明账本没开，这是预期状态，记 debug 日志即可。</li>
 *     <li><b>口径违规必须让业务事务失败</b>：其它异常（单位缺失、数量非法、占用量超过实物量）
 *     一律向上抛，让"分波次"这一步连同账本一起回滚。账记不上就不许任务行进入待下架态。</li>
 *     <li><b>幂等键 = {@code ALLOCATE:wm_om_qm_i:<id>}</b>：一行任务只占一次量。
 *     重复分波次（哪怕换了新的 {@code wave_id}）只会命中流水唯一键重放，
 *     不会二次增加 {@code allocated_outbound_qty}——这就是「占用只增不减、不重复计数」的实现点。</li>
 * </ol>
 *
 * <p>
 * 8 列主键的取值口径（与 {@link S1LotKey} 的 javadoc 对齐，<b>注意与 PUTAWAY 不同</b>）：
 * {@code location_code <- wm_om_qm_i.bin_id}（库位）、
 * {@code pallet_id <- wm_om_qm_i.tin_id}（托盘）、
 * {@code goods_batch <- goodsBatch}、{@code pro_data <- proData}、
 * 单位取 {@code base_unit}、数量取 {@code base_goodscount}。
 * </p>
 *
 * <p>
 * <b>为什么数量不做兜底：</b>入库侧 {@code wm_to_up_goods.base_goodscount} 经常为空，
 * 所以上架钩子回退到 {@code goods_qua}。出库侧不一样——{@code om_quat} 是**出货数量**，
 * 可能按 {@code goods_unit}（箱）计，直接拿来记 {@code base_unit} 的账会把单位口径搅混，
 * 而账本的不变量要求同一余额行单位唯一。因此这里<b>只认 {@code base_goodscount}</b>，
 * 缺失即拒绝，绝不静默按 0 或按出货数量记账。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1AllocateLedgerHook {

    private static final Logger LOG = LoggerFactory.getLogger(S1AllocateLedgerHook.class);

    /** 幂等键前缀：一行出库任务只占一次量。格式见 M2 接口契约 §1「{@code <op_type>:<biz_table>:<biz_id>}」。 */
    static final String BIZ_KEY_PREFIX = "ALLOCATE:wm_om_qm_i:";

    /** 出库口径的「可占用」前置态：{@code I}=未分波次初值、{@code N}=已分波次待下架。{@code Y} 已确认下架，不得再占。 */
    private static final String BIN_STA_INITIAL = "I";
    private static final String BIN_STA_WAVED = "N";

    private final S1LedgerService ledgerService;
    private final S1LedgerProperties properties;

    public S1AllocateLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties) {
        this.ledgerService = ledgerService;
        this.properties = properties;
    }

    /**
     * 波次生成后记账。必须在业务事务内调用，否则回滚语义不成立。
     *
     * @param task       参与本次分波次的出库任务行（调用前已落库 {@code wave_id} 与 {@code bin_sta='N'}）
     * @param operatorId 操作人登录名，可为空（空则用 {@code s1.ledger.default-operator} 兜底）
     * @return 真正记了账（或重放）返回 {@code true}；行不可占用或账本未开启返回 {@code false}
     */
    public boolean afterWaveGenerated(WmOmQmI task, String operatorId) {
        if (!isAllocatable(task)) {
            return false;
        }
        S1LedgerCommand cmd = toCommand(task, properties.getWarehouse(), operatorId);
        try {
            ledgerService.post(cmd);
            return true;
        } catch (S1LedgerDisabledException disabled) {
            LOG.debug("账本未开启，跳过分波次占用记账：wmOmQmIId={}，原因：{}",
                    task.getId(), disabled.getMessage());
            return false;
        }
    }

    /**
     * 判断一行出库任务是否处于「可以占用」的前置态。
     *
     * <p>
     * 出库口径 {@code bin_sta}：{@code I}=未分波次初值（上游插入）/ {@code N}=已分波次待下架（占用生效）/
     * {@code Y}=已确认下架。<b>与入库表 {@code wm_in_qm_i} 的同名字母语义相反，不得混用。</b>
     * </p>
     *
     * <p>
     * {@code Y} 必须排除：已确认下架的行早已出过库，再占一次会凭空造出占用。
     * 注意 {@code waveGen} 的 UPDATE 没有 {@code bin_sta} 过滤条件，会把 {@code Y} 也改回 {@code N}，
     * 那是既有业务缺陷（本次不改，已登记为风险），但账本这边必须自己守住。
     * </p>
     */
    static boolean isAllocatable(WmOmQmI task) {
        if (task == null) {
            return false;
        }
        String binSta = StrUtil.trimToEmpty(task.getBinSta());
        return BIN_STA_INITIAL.equals(binSta) || BIN_STA_WAVED.equals(binSta);
    }

    /**
     * 把出库任务行翻译成 ALLOCATE 命令。抽成包内静态方法，便于不启动容器就能测映射口径。
     */
    static S1LedgerCommand toCommand(WmOmQmI task, String warehouse, String operatorId) {
        if (task == null) {
            throw new S1LedgerViolationException("出库任务行为空，无法记 ALLOCATE");
        }
        String taskId = requireText(task.getId(), "wm_om_qm_i.id", null);
        String locationCode = requireText(task.getBinId(), "库位 bin_id", taskId);
        String cusCode = requireText(task.getCusCode(), "货主 cus_code", taskId);
        String goodsId = requireText(task.getGoodsId(), "商品 goods_id", taskId);
        String unit = requireText(task.getBaseUnit(), "计量单位 base_unit", taskId);

        String qtyText = requireText(task.getBaseGoodscount(), "数量 base_goodscount", taskId);
        BigDecimal qty;
        try {
            qty = new BigDecimal(qtyText.trim());
        } catch (NumberFormatException ex) {
            throw new S1LedgerViolationException("分波次数量不是合法数字：" + qtyText
                    + "，wm_om_qm_i.id=" + taskId);
        }

        S1LotKey key = S1LotKey.builder()
                .warehouseCode(requireText(warehouse, "s1.ledger.warehouse", taskId))
                .storageBucket(S1LedgerPosting.BUCKET_ON_HAND)
                .locationCode(locationCode)
                .palletId(orEmpty(task.getTinId()))
                .cusCode(cusCode)
                .goodsId(goodsId)
                .goodsBatch(orEmpty(task.getGoodsBatch()))
                .proData(orEmpty(task.getProData()))
                .build();

        return S1LedgerCommand.builder()
                .op(S1LedgerOp.ALLOCATE)
                .key(key)
                .qty(qty)
                .baseUnit(unit)
                .orderId(StrUtil.trimToNull(task.getOmNoticeId()))
                .operatorId(StrUtil.trimToNull(operatorId))
                .bizIdemKey(BIZ_KEY_PREFIX + taskId)
                .build();
    }

    private static String requireText(String value, String field, String taskId) {
        if (StrUtil.isBlank(value)) {
            throw new S1LedgerViolationException("分波次记账缺少必需字段：" + field
                    + (taskId == null ? "" : "，wm_om_qm_i.id=" + taskId));
        }
        return value.trim();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
