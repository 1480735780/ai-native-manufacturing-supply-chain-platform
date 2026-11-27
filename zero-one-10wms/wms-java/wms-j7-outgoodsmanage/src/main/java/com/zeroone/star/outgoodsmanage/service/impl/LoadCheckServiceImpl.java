package com.zeroone.star.outgoodsmanage.service.impl;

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
import com.zeroone.star.outgoodsmanage.mapper.LoadCheckMapper;
import com.zeroone.star.outgoodsmanage.service.ILoadCheckService;
import com.zeroone.star.project.dto.j7.outdetail.OutDetailDTO;
import com.zeroone.star.project.dto.j7.outdetail.OutDetailExcelDTO;
import com.zeroone.star.project.dto.j7.zccheck.BatchCheckDTO;
import com.zeroone.star.project.dto.j7.zccheck.CheckDTO;
import org.mapstruct.Mapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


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

    @Override
    public List<CheckDTO> updateBatchCheck(List<CheckDTO> checkDTOs) {

        int checkDOS = loadCheckMapper.updateBatchCheck(checkDTOs);
        if (checkDOS>0) return checkDTOs;
        else
            return null;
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
