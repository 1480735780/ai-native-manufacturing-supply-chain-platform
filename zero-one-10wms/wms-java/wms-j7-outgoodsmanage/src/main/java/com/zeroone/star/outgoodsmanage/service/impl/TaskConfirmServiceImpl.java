package com.zeroone.star.outgoodsmanage.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.zeroone.star.outgoodsmanage.entity.WmOmQmI;
import com.zeroone.star.outgoodsmanage.mapper.TaskConfirMapper;
import com.zeroone.star.outgoodsmanage.service.TaskConfirmService;
import com.zeroone.star.project.dto.j7.taskconfirm.ModifyTaskDTO;
import com.zeroone.star.project.s1.event.S1ActorResolver;
import com.zeroone.star.project.s1.event.S1EventType;
import com.zeroone.star.project.s1.event.S1OpStateEvent;
import com.zeroone.star.project.s1.event.S1OpsStateEventWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.List;

/**
 * <p>
 * 描述：任务确认Service实现类
 * </p>
 *
 * <p>
 * S1 Day 0 改造（设计文档 M0 阶段）：
 * </p>
 * <ol>
 *     <li>补 {@code @Transactional}：原实现「先 update 再 return」无事务，
 *     一旦后续埋点写失败或连接异常，会出现「业务改了但没流水」的半成品状态。</li>
 *     <li>批量更新前先按 {@code id ASC FOR UPDATE} 拿到变更前快照，
 *     既固定了 S1 全局锁序（消除 j6/j7 锁序反转死锁），
 *     也让埋点能判断「这一行是否真的发生了状态跃迁」。</li>
 *     <li>只对真实跃迁写事件：重复确认、重复点击不得往流水里灌假样本，
 *     否则轴二产能与轴三软心跳的基线会被同一件事重复计数拖歪。</li>
 *     <li>对外返回值语义保持不变（1 成功 / -1 失败），调用方无需改动。</li>
 * </ol>
 *
 * <p>
 * 刻意不写的两件事：
 * </p>
 * <ul>
 *     <li>不推导 {@code complexity_bucket}／{@code sku_count}：这两项需要订单级
 *     SKU 聚合与跨区信息，M0 阶段没有可靠来源，强行按默认值写死会污染轴二的分复杂度工时；
 *     留空交给 M1a 的快照管线统一富化。</li>
 *     <li>不把 {@code bin_id} 塞进 {@code bin_area}：库位（bin）与库区（area）是两回事，
 *     混用会让轴三的「同区对照正常否」判据直接失效。</li>
 * </ul>
 *
 * @author zjx
 * @since 2025/3/2
 */
@Service
public class TaskConfirmServiceImpl extends ServiceImpl<TaskConfirMapper, WmOmQmI> implements TaskConfirmService {

    /**
     * 已确认/已下架标记。{@code wm_om_qm_i.bin_sta} 取 {@code Y} 表示该行已确认下架，
     * 待下架区间为 {@code N}/{@code I}。
     */
    private static final String BIN_STA_CONFIRMED = "Y";

    @Autowired
    TaskConfirMapper taskConfirMapper;

    @Resource
    private S1OpsStateEventWriter s1EventWriter;

    @Resource
    private S1ActorResolver s1ActorResolver;

    // 修改任务
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int modifyTask(ModifyTaskDTO modifyTaskDTO) {
        WmOmQmI before = (modifyTaskDTO == null || modifyTaskDTO.getId() == null)
                ? null
                : taskConfirMapper.selectByIdForUpdate(modifyTaskDTO.getId());

        int updated = taskConfirMapper.modifyTask(modifyTaskDTO);

        // 改派作业人必须留 ASSIGNED 痕迹：否则轴三会把他人的产出记到原作业人头上，
        // 「相对个人基线的断崖」判据直接失真。其余字段变更属于属性编辑，不产生状态事件。
        if (updated > 0 && before != null && modifyTaskDTO.getAssignTo() != null
                && !modifyTaskDTO.getAssignTo().equals(before.getAssignTo())) {
            appendEvent(before, S1EventType.Action.ASSIGNED);
        }
        return updated;
    }

    /**
     * 批量设置接收人
     * @param ids 传入id
     * @param receiverName 接收人姓名
     * @return 1 成功 / -1 失败
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int batchSetReceiver(List<String> ids, String receiverName) {
        if (ids == null || ids.isEmpty()) {
            return -1;
        }
        List<WmOmQmI> before = taskConfirMapper.selectByIdsForUpdate(ids);

        UpdateWrapper<WmOmQmI> wrapper = new UpdateWrapper<>();
        wrapper.in("id", ids).set("assign_to", receiverName);
        int update = taskConfirMapper.update(null, wrapper);

        if (update > 0) {
            for (WmOmQmI row : before) {
                if (assigneeChanged(row.getAssignTo(), receiverName)) {
                    appendEvent(row, S1EventType.Action.ASSIGNED);
                }
            }
            return 1;
        }
        return -1;
    }

    /**
     * 批量确认
     * @param ids 传入id
     * @return 1 成功 / -1 失败
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int batchConfirmTask(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return -1;
        }
        List<WmOmQmI> before = taskConfirMapper.selectByIdsForUpdate(ids);

        UpdateWrapper<WmOmQmI> wrapper = new UpdateWrapper<>();
        wrapper.in("id", ids).set("bin_sta", BIN_STA_CONFIRMED);
        int update = taskConfirMapper.update(null, wrapper);

        if (update > 0) {
            for (WmOmQmI row : before) {
                // 已经是 Y 的行属于重复确认，不是跃迁，不写事件
                if (!BIN_STA_CONFIRMED.equals(row.getBinSta())) {
                    appendEvent(row, S1EventType.Action.COMPLETED);
                }
            }
            return 1;
        }
        return -1;
    }

    /**
     * 上报一条 TASK_CONFIRM 工序的状态事件。
     * <p>事件写入内部已做幂等（唯一键命中即忽略）与 fail-open 降级，
     * 因此这里不需要 try/catch，也不会因为埋点失败而掩盖主业务异常。</p>
     */
    private void appendEvent(WmOmQmI row, String action) {
        if (row == null || row.getId() == null) {
            return;
        }
        S1OpStateEvent event = S1OpStateEvent.builder()
                .stage(S1EventType.Stage.TASK_CONFIRM)
                .action(action)
                .entityType(S1EventType.EntityType.WM_OM_QM_I)
                .entityId(row.getId())
                .orderId(row.getOmNoticeId())
                .waveId(row.getWaveId())
                .cusCode(row.getCusCode())
                .operatorId(s1ActorResolver.currentUserKey())
                .totalQty(parseDecimal(row.getBaseGoodscount()))
                .build();
        s1EventWriter.append(event);
    }

    private boolean assigneeChanged(String before, String after) {
        String left = before == null ? "" : before.trim();
        String right = after == null ? "" : after.trim();
        return !left.equals(right);
    }

    private BigDecimal parseDecimal(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            // 历史数据里存在非数值脏值，埋点不应因此失败，按未知数量处理
            return null;
        }
    }
}
