package com.zeroone.star.exportmana.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.zeroone.star.exportmana.entity.ManyReceipts;
import com.zeroone.star.exportmana.mapper.ManyReceiptsMapper;
import com.zeroone.star.exportmana.service.ManyReceiptsService;
import com.zeroone.star.project.dto.PageDTO;
import com.zeroone.star.project.dto.j8.shipmentmana.manyreceipts.ManyRecepitsDTO;
import com.zeroone.star.project.query.j8.shipmentmana.manyreceipts.ManyReceiptsQuery;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import org.mapstruct.Mapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * @author 陈尚益
 * @description 针对表【wm_om_notice_h(出库通知抬头)】的数据库操作Service实现
 * @createDate 2025-03-01 10:38:33
 */

@Mapper(componentModel = "spring")
interface MsManyReceiptsMapper {
    ManyRecepitsDTO manyReceiptsToManyRecepitsDTO(ManyReceipts manyReceipts);

    ManyReceipts manyRecepitsDTOToManyReceipts(ManyRecepitsDTO manyRecepitsDTO);

}


@Service
public class ManyReceiptsServiceImpl extends ServiceImpl<ManyReceiptsMapper, ManyReceipts>
        implements ManyReceiptsService {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger(ManyReceiptsServiceImpl.class);

    @Autowired
    private MsManyReceiptsMapper msManyReceiptsMapper;

    @Resource
    private S1OpsStateEventWriter s1EventWriter;

    @Resource
    private S1ActorResolver s1ActorResolver;

    @Override
    public PageDTO<ManyRecepitsDTO> queryManyReceiptsList(ManyReceiptsQuery manyReceiptsQuery) {
        Page<ManyReceipts> page = new Page<>(manyReceiptsQuery.getPageIndex(), manyReceiptsQuery.getPageSize());
        QueryWrapper<ManyReceipts> queryWrapper = new QueryWrapper<>();
        if (manyReceiptsQuery != null) {
            //动态添加客户订单号查询条件
            if (manyReceiptsQuery.getCoustomerOrederNo() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("im_cus_code", manyReceiptsQuery.getCoustomerOrederNo());
            }
            //动态添加备注查询条件
            if (manyReceiptsQuery.getRemark() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("om_beizhu", manyReceiptsQuery.getRemark());
            }
            //动态添加出货单号查询条件
            if (manyReceiptsQuery.getDeliveryNo() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("om_notice_id", manyReceiptsQuery.getDeliveryNo());
            }
            //动态添加客户代码查询条件
            if (manyReceiptsQuery.getCustomer() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.eq("cus_code", manyReceiptsQuery.getCustomer());
            }
            //动态添加回单日期最小查询条件
            if (manyReceiptsQuery.getReceiptStartTime() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.ge("delv_date", manyReceiptsQuery.getReceiptStartTime());
            }
            //动态添加回单日期最大查询条件
            if (manyReceiptsQuery.getReceiptEndTime() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.le("delv_date", manyReceiptsQuery.getReceiptEndTime());
            }
            //动态添加收货人姓名查询条件
            if (manyReceiptsQuery.getConsignee() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("delv_menber", manyReceiptsQuery.getConsignee());
            }
            //动态添加收货人手机号查询条件
            if (manyReceiptsQuery.getConsigneePhone() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("delv_mobile", manyReceiptsQuery.getConsigneePhone());
            }
            //动态添加承运人姓名查询条件
            if (manyReceiptsQuery.getCarrier() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("re_menber", manyReceiptsQuery.getCarrier());
            }
            //动态添加承运人手机号查询条件
            if (manyReceiptsQuery.getCarrierPhone() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("re_mobile", manyReceiptsQuery.getCarrierPhone());
            }
            //动态添加添加承运人车牌号查询条件
            if (manyReceiptsQuery.getCarrierCarNumber() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.like("re_carno", manyReceiptsQuery.getCarrierCarNumber());
            }
            //动态添加发货月台查询条件
            if (manyReceiptsQuery.getPlatNo() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.eq("om_plat_no", manyReceiptsQuery.getPlatNo());
            }
            //动态添加回单状态查询条件
            if (manyReceiptsQuery.getReceiptStatus() != null && !manyReceiptsQuery.getCoustomerOrederNo().equals("")) {
                queryWrapper.eq("om_sta", manyReceiptsQuery.getReceiptStatus());
            }
        }
        Page<ManyReceipts> manyReceiptsPage = baseMapper.selectPage(page, queryWrapper);
        return PageDTO.create(manyReceiptsPage, msManyReceiptsMapper::manyReceiptsToManyRecepitsDTO);
    }

    /**
     * 批量回单更新。
     * <p>
     * 与原实现的差异（都是修正，不是改功能）：
     * </p>
     * <ul>
     *     <li>补 {@code @Transactional}：原来逐条自动提交，中途失败会留下半截状态；</li>
     *     <li>按主键升序固定加锁顺序（S1 全局锁序第 4 级），消除跨模块并发写
     *     {@code wm_om_notice_h} 的锁序反转死锁；</li>
     *     <li>先读变更前状态，只为 {@code om_sta} 真的发生变化的行写流水。</li>
     * </ul>
     * <p>
     * <b>刻意保守的埋点口径：</b>代码库里没有任何地方为回单定下「完成」的字面量，
     * {@code om_sta} 的取值完全由调用方传入。因此这里只断言「发生了状态跃迁」，
     * <b>不断言「已回单完成」</b>；目标状态原文通过 {@code bizSeq} 写入
     * {@code biz_key_raw} 的尾段留档（例如
     * {@code W01|WM_OM_NOTICE|<id>|RETURN_RECEIPT|COMPLETED|1|回单完成}），
     * 便于 M1a 复核归类。把目标状态也纳入 biz_key 是必要的：
     * 否则同一张单据先置「作废」再置「回单完成」时，第二次会被唯一键误判成重复上报而丢弃。
     * 后续若确认了回单完成的字面量，应在此处加白名单，避免把非完成态也算作完成样本。
     * </p>
     *
     * @param manyReceiptsDTOList 待更新的回单数据
     * @return 实际更新成功的行数（与原来语义一致）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int updateListManyReceipts(List<ManyRecepitsDTO> manyReceiptsDTOList) {
        if (manyReceiptsDTOList == null || manyReceiptsDTOList.isEmpty()) {
            return 0;
        }

        List<ManyReceipts> pending = new ArrayList<>(manyReceiptsDTOList.size());
        for (ManyRecepitsDTO manyReceiptsDTO : manyReceiptsDTOList) {
            ManyReceipts manyReceipts = msManyReceiptsMapper.manyRecepitsDTOToManyReceipts(manyReceiptsDTO);
            if (manyReceipts != null && manyReceipts.getId() != null) {
                pending.add(manyReceipts);
            }
        }
        if (pending.isEmpty()) {
            return 0;
        }
        // 固定加锁顺序：id ASC
        pending.sort(Comparator.comparing(ManyReceipts::getId));

        Map<String, String> beforeStatus = loadBeforeStatus(
                pending.stream().map(ManyReceipts::getId).distinct().collect(Collectors.toList()));

        int count = 0;
        for (ManyReceipts manyReceipts : pending) {
            int i = baseMapper.updateById(manyReceipts);
            if (i > 0) {
                count++;
                appendReceiptEventIfTransition(manyReceipts, beforeStatus.get(manyReceipts.getId()));
            }
        }
        return count;
    }

    /**
     * 读取变更前 {@code om_sta}。加锁查询失败会直接抛出，让整个事务回滚——
     * 埋点可以降级，但「读不到变更前状态」意味着我们无从判断是否跃迁，
     * 这种情况下宁可失败也不能凭猜测写样本。
     */
    private Map<String, String> loadBeforeStatus(List<String> ids) {
        List<String> validIds = ids.stream().filter(Objects::nonNull).collect(Collectors.toList());
        if (validIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<ManyReceipts> rows = baseMapper.selectByIdsForUpdate(validIds);
        Map<String, String> result = new HashMap<>(rows.size() * 2);
        for (ManyReceipts row : rows) {
            if (row != null && row.getId() != null) {
                result.put(row.getId(), row.getOmSta());
            }
        }
        return result;
    }

    private void appendReceiptEventIfTransition(ManyReceipts row, String beforeStatus) {
        String afterStatus = row.getOmSta();
        if (afterStatus == null || afterStatus.trim().isEmpty()) {
            // updateById 不会把非空列改成 null，这里说明本次更新没动 om_sta，不是跃迁
            return;
        }
        if (afterStatus.equals(beforeStatus)) {
            LOGGER.debug("[S1Event] 回单状态未变化，跳过埋点：id={}, omSta={}", row.getId(), afterStatus);
            return;
        }
        S1OpStateEvent event = S1OpStateEvent.builder()
                .stage(S1EventType.Stage.RETURN_RECEIPT)
                .action(S1EventType.Action.COMPLETED)
                .entityType(S1EventType.EntityType.WM_OM_NOTICE)
                .entityId(row.getId())
                .orderId(row.getOmNoticeId())
                .cusCode(row.getCusCode())
                .operatorId(s1ActorResolver.currentUserKey())
                .bizSeq(afterStatus)
                .build();
        s1EventWriter.append(event);
    }
}
