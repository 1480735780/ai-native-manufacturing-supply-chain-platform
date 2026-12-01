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
 * 出库通知单被撤销 / 删除时的账本释放钩子（{@link S1LedgerOp#RELEASE}）。
 * </p>
 *
 * <p>
 * 这是 M2 六类写点钩子里的第六个，也是「占用只增不减」的另一半：
 * 分波次（{@link S1AllocateLedgerHook}）把任务行推进到 {@code bin_sta='N'} 时记
 * ALLOCATE，撤销通知单时必须把这份占用还回去，否则 {@code allocated_outbound_qty}
 * 会只涨不落，最终把可用量吃到 0 —— 业务上表现为「仓库明明有货，却再也分不出波次」。
 * </p>
 *
 * <p>
 * 落点选在 {@code WmOmNoticeHServiceImpl.removeNoticeH}：它是**唯一**会删除
 * {@code wm_om_qm_i} 中 {@code bin_sta='N'} 行的路径（{@code delMission} 只删
 * {@code bin_sta='I'}，动不到占用）。钩子必须在删除**之前**取行内容，与删除同一个事务。
 * </p>
 *
 * <p><b>三条口径</b></p>
 * <ol>
 *     <li><b>只释放真正占用过的行</b>：{@code bin_sta='N'} 之外（{@code I} 未分波次、
 *     {@code Y} 已确认下架）一律不记 RELEASE。{@code I} 从没占过，{@code Y} 的占用
 *     已在出库侧被消耗，再释放一次就是凭空创造可用量。</li>
 *     <li><b>幂等键 = {@code RELEASE:wm_om_qm_i:<id>}</b>：一行任务只释放一次。
 *     重复撤销（哪怕业务上点了两次）只会命中流水唯一键重放。</li>
 *     <li><b>释放不到时告警而不阻断</b>：历史数据里存在「占用过、但账本里没有这条余额行」
 *     的任务（账本自 F-045 起才建，之前的分波次没有账）。这种行 RELEASE 会把
 *     {@code allocated_outbound_qty} 减成负数，账本按不变量拒绝——此时若连带把
 *     「删除通知单」这个业务动作一起回滚，等于让历史数据永久卡死一条正常业务。
 *     所以这里记 WARN 后放行，并在日志里写明「该行未曾在账本中登记占用」。
 *     与 ALLOCATE 的不对称是**故意的**：ALLOCATE 失败会多算占用（危险），
 *     RELEASE 失败只是少减占用（保守，可被对账发现）。</li>
 * </ol>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Component
public class S1ReleaseLedgerHook {

    private static final Logger LOG = LoggerFactory.getLogger(S1ReleaseLedgerHook.class);

    /** 幂等键前缀：一行出库任务只释放一次。格式见 M2 接口契约 §1「{@code <op_type>:<biz_table>:<biz_id>}」。 */
    static final String BIZ_KEY_PREFIX = "RELEASE:wm_om_qm_i:";

    /** 出库口径中「已分波次待下架」的行才真正占用了 {@code allocated_outbound_qty}。 */
    private static final String BIN_STA_WAVED = "N";

    private final S1LedgerService ledgerService;
    private final S1LedgerProperties properties;

    public S1ReleaseLedgerHook(S1LedgerService ledgerService, S1LedgerProperties properties) {
        this.ledgerService = ledgerService;
        this.properties = properties;
    }

    /**
     * 通知单撤销时逐行释放占用。必须在业务事务内、删除任务行之前调用。
     *
     * @param task       即将被删除的出库任务行
     * @param operatorId 操作人登录名，可为空（空则用 {@code s1.ledger.default-operator} 兜底）
     * @return 真正记了账（或重放）返回 {@code true}；行未占用、账本未开启、
     *         或账本没有该行的占用记录返回 {@code false}
     */
    public boolean afterNoticeRemoved(WmOmQmI task, String operatorId) {
        if (!isReleasable(task)) {
            return false;
        }
        S1LedgerCommand cmd = toCommand(task, properties.getWarehouse(), operatorId);
        try {
            ledgerService.post(cmd);
            return true;
        } catch (S1LedgerDisabledException disabled) {
            LOG.debug("账本未开启，跳过撤销通知单的占用释放：wmOmQmIId={}，原因：{}",
                    task.getId(), disabled.getMessage());
            return false;
        } catch (S1LedgerViolationException violation) {
            // 最典型的是「释放量 > allocated_outbound_qty」= 这行从未在账本中登记过占用。
            // 放行删除，但把线索留在日志里，供 F-046 的对账与人工排查对账。
            LOG.warn("撤销通知单时账本拒绝释放占用（该行可能从未登记过占用，按未占用处理）："
                            + "wmOmQmIId={}，qty={}，原因：{}",
                    task.getId(), task.getBaseGoodscount(), violation.getMessage());
            return false;
        }
    }

    /**
     * 判断一行出库任务是否「真正占用过」，即撤销时需要释放。
     *
     * <p>
     * 出库口径 {@code bin_sta}：{@code I}=未分波次 / {@code N}=已分波次待下架（占用生效）/
     * {@code Y}=已确认下架。<b>与入库表 {@code wm_in_qm_i} 的同名字母语义相反。</b>
     * </p>
     */
    static boolean isReleasable(WmOmQmI task) {
        if (task == null) {
            return false;
        }
        return BIN_STA_WAVED.equals(StrUtil.trimToEmpty(task.getBinSta()));
    }

    /**
     * 把出库任务行翻译成 RELEASE 命令。抽成包内静态方法，便于不启动容器就能测映射口径。
     */
    static S1LedgerCommand toCommand(WmOmQmI task, String warehouse, String operatorId) {
        if (task == null) {
            throw new S1LedgerViolationException("出库任务行为空，无法记 RELEASE");
        }
        String taskId = requireText(task.getId(), "wm_om_qm_i.id", null);
        String locationCode = requireText(task.getBinId(), "库位 bin_id", taskId);
        String cusCode = requireText(task.getCusCode(), "货主 cus_code", taskId);
        String goodsId = requireText(task.getGoodsId(), "商品 goods_id", taskId);
        String unit = requireText(task.getBaseUnit(), "计量单位 base_unit", taskId);

        // 与 ALLOCATE 严格同源：释放量必须等于当初占用量，否则余额行会留下残余。
        String qtyText = requireText(task.getBaseGoodscount(), "数量 base_goodscount", taskId);
        BigDecimal qty;
        try {
            qty = new BigDecimal(qtyText.trim());
        } catch (NumberFormatException ex) {
            throw new S1LedgerViolationException("释放数量不是合法数字：" + qtyText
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
                .op(S1LedgerOp.RELEASE)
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
            throw new S1LedgerViolationException("释放占用缺少必需字段：" + field
                    + (taskId == null ? "" : "，wm_om_qm_i.id=" + taskId));
        }
        return value.trim();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
