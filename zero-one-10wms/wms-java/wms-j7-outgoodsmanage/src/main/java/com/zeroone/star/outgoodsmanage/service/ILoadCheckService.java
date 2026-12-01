package com.zeroone.star.outgoodsmanage.service;


import com.zeroone.star.project.dto.j7.zccheck.BatchCheckDTO;
import com.zeroone.star.project.dto.j7.zccheck.CheckDTO;

import java.util.List;

/**
 * <p>
 * 描述：
 * </p>
 *
 * @author chen
 * @since 2025/3/4 19:25
 */


public interface ILoadCheckService {
    List<CheckDTO> updateBatchCheck(List<CheckDTO> batchCheckDTO);

    /**
     * 一键复核：把选中的出库通知单整单置为「复核完成」。
     * <p>
     * 原实现写在 {@code LoadCheckController} 里，逐单 {@code UpdateWrapper} 更新且无事务，
     * 既无法保证加锁顺序，也无法在失败时整体回滚。S1 Day 0 改造后下沉到本服务：
     * </p>
     * <ul>
     *     <li>整个操作在单个事务内完成；</li>
     *     <li>先按 {@code id ASC} 加行锁读取变更前快照（S1 全局锁序第 4 级）；</li>
     *     <li>只对真实从「未完成」跃迁到「复核完成」的通知单写流水事件，
     *     重复复核不产生假样本。</li>
     * </ul>
     *
     * @param omNoticeIds 出库通知单号集合，调用方必须保证非空
     * @return 实际发生跃迁的通知单数量
     */
    int oneClickReview(List<String> omNoticeIds);
}
