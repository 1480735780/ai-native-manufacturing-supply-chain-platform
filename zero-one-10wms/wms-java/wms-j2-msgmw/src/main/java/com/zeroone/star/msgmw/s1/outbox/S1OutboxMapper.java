package com.zeroone.star.msgmw.s1.outbox;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * <p>{@code s1_notice_outbox} 的读写（注解式 SQL，与 {@code migrate_s1_m3_exec_safety.sql} 同源）。</p>
 *
 * <p>三条纪律：</p>
 * <ol>
 *   <li>抢占用 {@code SELECT ... FOR UPDATE SKIP LOCKED}，多实例并行时不会抢到同一行；</li>
 *   <li>所有状态推进都是 <b>带 token 的比较并交换</b>（{@code WHERE status=? AND fencing_token=?}），
 *       丢租约的 worker 写回时拿 0 行，不许覆盖新 worker 的结果；</li>
 *   <li>不依赖 MySQL "UPDATE SET 从左到右求值" 的隐含行为：新的 {@code fencing_token} 与
 *       {@code provider_req_id} 都在 Java 侧算好再落库。</li>
 * </ol>
 */
@Mapper
public interface S1OutboxMapper {

    String COLUMNS = "outbox_id AS outboxId, idempotency_key AS idempotencyKey, "
            + "dedupe_window_key AS dedupeWindowKey, execution_id AS executionId, cus_code AS cusCode, "
            + "channel AS channel, template_code AS templateCode, payload_json AS payloadJson, "
            + "status AS status, lease_owner AS leaseOwner, lease_until AS leaseUntil, "
            + "fencing_token AS fencingToken, provider_req_id AS providerReqId, "
            + "provider_biz_id AS providerBizId, manual_evidence AS manualEvidence, "
            + "retry_count AS retryCount, next_retry_at AS nextRetryAt, created_at AS createdAt, "
            + "updated_at AS updatedAt";

    /**
     * 抢占候选：只取到期的 PENDING，按入队顺序，锁住但不等待（SKIP LOCKED）。
     */
    @Select("SELECT " + COLUMNS + " FROM s1_notice_outbox "
            + "WHERE status = 'PENDING' AND (next_retry_at IS NULL OR next_retry_at <= NOW(3)) "
            + "ORDER BY created_at ASC, outbox_id ASC LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<S1OutboxEntry> selectClaimable(@Param("limit") int limit);

    /**
     * 抢占：expectedToken 是读到的旧 token，newToken/`providerReqId` 由调用方算好。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'SENDING', lease_owner = #{owner}, "
            + "lease_until = DATE_ADD(NOW(3), INTERVAL #{leaseSeconds} SECOND), "
            + "fencing_token = #{newToken}, provider_req_id = #{providerReqId} "
            + "WHERE outbox_id = #{outboxId} AND status = 'PENDING' AND fencing_token = #{expectedToken}")
    int claim(@Param("outboxId") String outboxId,
              @Param("expectedToken") long expectedToken,
              @Param("owner") String owner,
              @Param("leaseSeconds") int leaseSeconds,
              @Param("newToken") long newToken,
              @Param("providerReqId") String providerReqId);

    /**
     * 回写成功：必须带 status 与 fencing_token 双条件。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'SENT', provider_biz_id = #{providerBizId}, "
            + "lease_owner = NULL, lease_until = NULL, updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'SENDING' AND fencing_token = #{token}")
    int markSent(@Param("outboxId") String outboxId,
                 @Param("token") long token,
                 @Param("providerBizId") String providerBizId);

    /**
     * 可重试失败：回 PENDING，清租约，写下一次到期时间（已含抖动）。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'PENDING', retry_count = #{retryCount}, "
            + "next_retry_at = #{nextRetryAt}, lease_owner = NULL, lease_until = NULL, "
            + "provider_biz_id = NULL, updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'SENDING' AND fencing_token = #{token}")
    int reschedule(@Param("outboxId") String outboxId,
                   @Param("token") long token,
                   @Param("retryCount") int retryCount,
                   @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /**
     * 永久失败（手机号非法、模板不存在）或重试次数耗尽：DEAD。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'DEAD', lease_owner = NULL, lease_until = NULL, "
            + "manual_evidence = #{evidence}, updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'SENDING' AND fencing_token = #{token}")
    int markDead(@Param("outboxId") String outboxId,
                 @Param("token") long token,
                 @Param("evidence") String evidence);

    /**
     * 投递结果未知（超时/连接断开/未知异常）：转 MANUAL_CHECK，等人工裁决，绝不自动重试。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'MANUAL_CHECK', lease_owner = NULL, "
            + "lease_until = NULL, manual_evidence = #{evidence}, updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'SENDING' AND fencing_token = #{token}")
    int markManualCheck(@Param("outboxId") String outboxId,
                        @Param("token") long token,
                        @Param("evidence") String evidence);

    /**
     * 租约过期的 SENDING 全部转 MANUAL_CHECK（唯一允许不校验 token 的状态推进：
     * 它针对的是"已无人负责"的行，且只从 SENDING 出发）。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'MANUAL_CHECK', "
            + "manual_evidence = CONCAT('LEASE_EXPIRED:', IFNULL(provider_req_id, ''), ':', IFNULL(lease_owner, '')), "
            + "lease_owner = NULL, lease_until = NULL, updated_at = NOW(3) "
            + "WHERE status = 'SENDING' AND lease_until IS NOT NULL AND lease_until <= NOW(3)")
    int sweepExpiredLeases();

    /**
     * 取消：只能打断 PENDING。影响行数 0 → 调用方返 409，避免"取消一个已经在发的通知"。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'CANCELLED', updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'PENDING'")
    int cancel(@Param("outboxId") String outboxId);

    /**
     * 人工裁决为"再发一次"：强制递增 fencing_token 并生成新的 provider_req_id，重置重试计数。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'PENDING', fencing_token = #{newToken}, "
            + "provider_req_id = #{providerReqId}, retry_count = 0, next_retry_at = NOW(3), "
            + "lease_owner = NULL, lease_until = NULL, manual_evidence = #{evidence}, updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'MANUAL_CHECK' AND fencing_token = #{expectedToken}")
    int resolveRetryOnce(@Param("outboxId") String outboxId,
                         @Param("expectedToken") long expectedToken,
                         @Param("newToken") long newToken,
                         @Param("providerReqId") String providerReqId,
                         @Param("evidence") String evidence);

    /**
     * 人工裁决为"放弃"：转 DEAD 并留下凭证。
     */
    @Update("UPDATE s1_notice_outbox SET status = 'DEAD', manual_evidence = #{evidence}, "
            + "lease_owner = NULL, lease_until = NULL, updated_at = NOW(3) "
            + "WHERE outbox_id = #{outboxId} AND status = 'MANUAL_CHECK'")
    int resolveAbandon(@Param("outboxId") String outboxId, @Param("evidence") String evidence);

    @Select("SELECT " + COLUMNS + " FROM s1_notice_outbox WHERE outbox_id = #{outboxId}")
    S1OutboxEntry selectById(@Param("outboxId") String outboxId);

    /**
     * 入队一行通知。为什么插入语句要显式列出列：{@code s1_notice_outbox} 的
     * {@code next_retry_at}/{@code created_at}/{@code updated_at} 都有默认值，
     * 让数据库自己填比在 Java 里算时钟更稳（多实例不会因为机器时间差把
     * 「到期」判得不一样）。{@code status} 显式写 'PENDING'，不依赖默认值。
     */
    @Insert("INSERT INTO s1_notice_outbox (outbox_id, idempotency_key, dedupe_window_key, "
            + "execution_id, cus_code, channel, template_code, payload_json, status, "
            + "fencing_token, retry_count) VALUES (#{outboxId}, #{idempotencyKey}, "
            + "#{dedupeWindowKey}, #{executionId}, #{cusCode}, #{channel}, #{templateCode}, "
            + "#{payloadJson}, 'PENDING', 0, 0)")
    int insert(S1OutboxEntry entry);

    /**
     * 按 24h 去重键找已入队的那一行：唯一键冲突时用它把「重复」翻译成「已经排过队了」，
     * 而不是让调用方收到 500。
     */
    @Select("SELECT " + COLUMNS + " FROM s1_notice_outbox WHERE dedupe_window_key = #{dedupeWindowKey}")
    S1OutboxEntry selectByDedupeWindowKey(@Param("dedupeWindowKey") String dedupeWindowKey);
}
