package com.zeroone.star.outgoodsmanage.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeroone.star.outgoodsmanage.entity.WmOmNoticeH;
import com.zeroone.star.outgoodsmanage.service.IWmOmNoticeHService;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;

import com.zeroone.star.outgoodsmanage.entity.LoadCheckDO;
import com.zeroone.star.outgoodsmanage.entity.OutDetailDO;
import com.zeroone.star.outgoodsmanage.entity.OutDetailExcelDO;
import com.zeroone.star.outgoodsmanage.entity.WmToDownGoods;
import com.zeroone.star.outgoodsmanage.mapper.LoadCheckMapper;
import com.zeroone.star.outgoodsmanage.mapper.WmToDownGoodsMapper;
import com.zeroone.star.outgoodsmanage.s1.ledger.S1DeductLedgerHook;
import com.zeroone.star.outgoodsmanage.service.ILoadCheckService;
import com.zeroone.star.project.dto.j7.outdetail.OutDetailDTO;
import com.zeroone.star.project.dto.j7.outdetail.OutDetailExcelDTO;
import com.zeroone.star.project.dto.j7.zccheck.BatchCheckDTO;
import com.zeroone.star.project.dto.j7.zccheck.CheckDTO;
import org.mapstruct.Mapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;


@Mapper(componentModel = "spring")
interface MsLoadCheckMapper{
    /**
     * 将BatchCheckDTO 转为 LoadCheckDO 对象
     * @param loadCheckDO
     * @return
     */
    CheckDTO loadCheckDOToCheckDTO(LoadCheckDO loadCheckDO);

}
/**
 * <p>
 * 描述：
 * </p>
 *
 * @author chen
 * @since 2025/3/4 19:25
 */

@Service
public class LoadCheckServiceImpl implements ILoadCheckService{

    /**
     * 「复核完成」终态字面量。既有实现里直接以中文字面量比较与写入，
     * 这里沿用同一字面量，不引入新枚举，避免与存量数据不一致。
     */
    private static final String OM_STA_REVIEWED = "复核完成";

    private static final Logger LOG = LoggerFactory.getLogger(LoadCheckServiceImpl.class);

    @Resource
    LoadCheckMapper loadCheckMapper;

    @Resource
    MsLoadCheckMapper msMapper;

    @Resource
    private IWmOmNoticeHService wmOmNoticeHService;

    @Resource
    private S1OpsStateEventWriter s1EventWriter;

    @Resource
    private S1ActorResolver s1ActorResolver;

    @Resource
    private WmToDownGoodsMapper wmToDownGoodsMapper;

    /** M2 账本：复核完成即扣减在途实物（DEDUCT）。开关默认关闭时钩子静默跳过。 */
    @Resource
    private S1DeductLedgerHook s1DeductLedgerHook;

    /**
     * 批量复核。
     * <p>
     * M2 账本改造（契约 §2.6 路 A）：这条 JOIN UPDATE 是本仓唯一「同时写实际完成数量
     * （{@code a.goods_quaok}）与终态（{@code b.om_sta='复核完成'}）」的地方，因此是
     * {@code DEDUCT} 的唯一落点。为此补了三件事，都不改变既有对外行为：
     * </p>
     * <ul>
     *   <li><b>加事务</b>：原来是逐条自动提交，账本与业务无法同进同退；</li>
     *   <li><b>先按主键加锁读</b>：{@code updateBatchCheck} 只回影响行数，读不出
     *       {@code base_goodscount}，账本无从扣减；且必须先于 UPDATE 拿锁，否则并发复核
     *       会读到别人改过的值；</li>
     *   <li><b>UPDATE 之后再记账</b>：先确认这一行真的被复核写入（{@code rows > 0}），
     *       再扣在途实物。顺序反了会在 UPDATE 影响 0 行时凭空扣掉一笔库存。</li>
     * </ul>
     * <p>
     * 账本口径违规（缺 {@code base_unit}、缺 {@code base_goodscount}、在途余额不足等）一律上抛，
     * 让整批复核回滚 —— 账本不变量 D3 是 0 容忍，不允许「先记一半再说」。
     * </p>
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public List<CheckDTO> updateBatchCheck(List<CheckDTO> checkDTOs) {

        // 空入参直接返回：那是一条 foreach 拼出来的 JOIN UPDATE，空集合会拼出残缺的 SQL
        // （WHERE a.id = 后面什么都没有），在数据库里必然报错。提前返回既省一次无谓的
        // 加锁查询，也避免把一个必然失败的 SQL 送进去。控制器拿到 null 会转成失败响应。
        if (checkDTOs == null || checkDTOs.isEmpty()) {
            return null;
        }

        // 加行锁读变更前的下架明细：既固定锁序，也拿到账本扣减所需的 base_goodscount / base_unit
        List<WmToDownGoods> before = lockDownGoodsRows(checkDTOs);

        int checkDOS = loadCheckMapper.updateBatchCheck(checkDTOs);
        if (checkDOS>0) {
            deductForLedger(before);
            return checkDTOs;
        }
        else
            return null;
    }

    /**
     * 按主键升序加锁读取下架明细。
     * <p>
     * 入参里的 {@code id} 可能重复（同一行被多选），去重后按升序取锁，与
     * {@code selectByIdForUpdate}、{@code selectByGoodsAndOrderForUpdate} 同一口径。
     * 空入参直接返回空列表，不发起查询。
     * </p>
     */
    private List<WmToDownGoods> lockDownGoodsRows(List<CheckDTO> checkDTOs) {
        if (checkDTOs == null || checkDTOs.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (CheckDTO dto : checkDTOs) {
            if (dto != null && StrUtil.isNotBlank(dto.getId())) {
                ids.add(dto.getId().trim());
            }
        }
        if (ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> ordered = new ArrayList<>(ids);
        Collections.sort(ordered);
        List<WmToDownGoods> rows = wmToDownGoodsMapper.selectByIdsForUpdate(ordered);
        return rows == null ? Collections.emptyList() : rows;
    }

    /**
     * 逐行扣减在途实物。
     * <p>
     * 逐行而非批量：账本按 8 列主键加锁逐行做守恒校验，批量会让「哪一行违规」不可定位。
     * 回查不到的行说明并发被删，跳过并记 warn，不因此让整批复核失败 —— 那一行本来也没被记账。
     * </p>
     */
    private void deductForLedger(List<WmToDownGoods> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        String operatorId = s1ActorResolver.currentUserKey();
        for (WmToDownGoods row : rows) {
            if (row == null || StrUtil.isBlank(row.getId()) || !seen.add(row.getId())) {
                continue;
            }
            s1DeductLedgerHook.afterReviewed(row, OM_STA_REVIEWED, operatorId);
        }
    }

    /**
     * 一键复核。
     * <p>
     * 与既有实现的行为差异只有三点，都是修正而非功能变更：
     * 加了事务（原来逐条自动提交，中途失败会留下半截状态）、
     * 固定了加锁顺序（按主键升序 {@code FOR UPDATE}）、
     * 以及只为真实跃迁的通知单写流水（原来重复点一次就重新刷一遍更新时间）。
     * 返回值的「成功/失败」语义与原来一致：全部处理完毕返回条数，异常向上抛由控制器转成失败响应。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int oneClickReview(List<String> omNoticeIds) {
        if (omNoticeIds == null || omNoticeIds.isEmpty()) {
            return 0;
        }

        // 加行锁读变更前快照：既固定锁序，也用来判断这一单是否真的发生了状态跃迁
        List<WmOmNoticeH> before = loadCheckMapper.selectNoticeForUpdate(omNoticeIds);

        for (String omNoticeId : omNoticeIds) {
            UpdateWrapper<WmOmNoticeH> wrapper = new UpdateWrapper<>();
            wrapper.eq("om_notice_id", omNoticeId).set("om_sta", OM_STA_REVIEWED);
            wmOmNoticeHService.update(new WmOmNoticeH(), wrapper);
        }

        int transitioned = 0;
        for (WmOmNoticeH row : before) {
            // 已经是「复核完成」的单子属于重复复核，不是跃迁，不写事件
            if (OM_STA_REVIEWED.equals(row.getOmSta())) {
                continue;
            }
            appendEvent(row);
            transitioned++;
        }
        return transitioned;
    }

    /**
     * 上报一条 LOAD_RECHECK / COMPLETED 事件。
     * <p>
     * 实体表是 {@code wm_om_notice_h}，因此 {@code entity_type} 用 {@code WM_OM_NOTICE}；
     * {@code wm_notice_conf} 属回单确认表，由 {@code ReceiptServiceImpl} 负责，两者不可混记。
     * </p>
     */
    private void appendEvent(WmOmNoticeH row) {
        if (row == null || row.getId() == null) {
            return;
        }
        S1OpStateEvent event = S1OpStateEvent.builder()
                .stage(S1EventType.Stage.LOAD_RECHECK)
                .action(S1EventType.Action.COMPLETED)
                .entityType(S1EventType.EntityType.WM_OM_NOTICE)
                .entityId(row.getId())
                .orderId(row.getOmNoticeId())
                .cusCode(row.getCusCode())
                .ocusCode(row.getOcusCode())
                .operatorId(s1ActorResolver.currentUserKey())
                .build();
        s1EventWriter.append(event);
    }
}
