package com.zeroone.star.project.s2.accept;

import lombok.Builder;
import lombok.Data;

/**
 * {@code wm_lot_channel_policy} 的一行：库位 × 托盘 × 批次的渠道隔离标。
 *
 * <p>7 列唯一键 = {@code warehouse_code + cus_code + goods_id + goods_batch + pro_data +
 * location_code + pallet_id}，防同托盘双批次撞键。</p>
 */
@Data
@Builder
public class LotChannelPolicyRow {

    private String policyId;
    private String warehouseCode;
    private String cusCode;
    private String goodsId;
    private String goodsBatch;
    private String proData;
    private String locationCode;
    private String palletId;
    private String proSource;
    private String allowedChannels;
    private String blockedChannels;
    private boolean specialAcceptFlag;
    private String sourceRecordId;
    private Integer version;
}
