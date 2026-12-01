package com.zeroone.star.msgmw.s1.outbox;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>Outbox 状态机的唯一入口。<b>发信不在本类里做</b>：worker 先在这里抢占并提交，
 * 再在事务外调用 {@link S1NoticeSender}，最后回到这里带 token 写回结果。</p>
 *
 * <p>为什么抢占要单独一个事务：{@code FOR UPDATE SKIP LOCKED} 的锁只在事务内存活，
 * 如果把"发信"包在同一事务里，一条通道超时就会把整批行锁住几十秒，其他实例全部空转。</p>
 */
@Service
public class S1OutboxService {

    private static final Logger log = LoggerFactory.getLogger(S1OutboxService.class);

    /** 人工裁决动作。 */
    public static final String ACTION_RETRY_ONCE = "RETRY_ONCE";

    public static final String ACTION_ABANDON = "ABANDON";

    private static final DateTimeFormatter DEDUPE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final S1OutboxMapper outboxMapper;

    private final S1OutboxProperties properties;

    public S1OutboxService(S1OutboxMapper outboxMapper, S1OutboxProperties properties) {
        this.outboxMapper = outboxMapper;
        this.properties = properties;
    }

    /**
     * 抢占一批到期行，逐行 CAS 推进到 SENDING 并返回本实例负责的行。
     *
     * <p>返回值里的对象已经反映了新状态（status/lease/token/providerReqId），
     * worker 直接拿去发信、回写时用同一份 token。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public List<S1OutboxEntry> claimBatch(String owner, int limit, int leaseSeconds) {
        List<S1OutboxEntry> candidates = outboxMapper.selectClaimable(limit);
        List<S1OutboxEntry> claimed = new ArrayList<>(candidates.size());
        LocalDateTime now = LocalDateTime.now();
        for (S1OutboxEntry row : candidates) {
            long expected = row.tokenValue();
            long next = expected + 1;
            String reqId = providerReqId(row.getOutboxId(), next);
            int affected = outboxMapper.claim(row.getOutboxId(), expected, owner, leaseSeconds, next, reqId);
            if (affected == 0) {
                // 理论上不该发生（行已被本事务 FOR UPDATE 锁住），留一条日志便于发现并发缺陷。
                log.warn("S1 outbox 抢占落空，跳过：outboxId={}，expectedToken={}，owner={}",
                        row.getOutboxId(), expected, owner);
                continue;
            }
            row.setStatus(S1OutboxStatus.SENDING);
            row.setLeaseOwner(owner);
            row.setLeaseUntil(now.plusSeconds(Math.max(1, leaseSeconds)));
            row.setFencingToken(next);
            row.setProviderReqId(reqId);
            claimed.add(row);
        }
        return claimed;
    }

    /**
     * 把租约过期的 SENDING 全部转 MANUAL_CHECK。返回影响行数。
     */
    @Transactional(rollbackFor = Exception.class)
    public int sweepExpiredLeases() {
        int affected = outboxMapper.sweepExpiredLeases();
        if (affected > 0) {
            log.warn("S1 outbox 有 {} 条 SENDING 租约到期，已转人工核查（不自动重试）", affected);
        }
        return affected;
    }

    /**
     * 按发信结果推进状态。四分类必须严格区分，见 {@link S1NoticeSendResult}。
     */
    @Transactional(rollbackFor = Exception.class)
    public void complete(S1OutboxEntry entry, S1NoticeSendResult result) {
        String outboxId = entry.getOutboxId();
        long token = entry.tokenValue();
        switch (result.getOutcome()) {
            case SENT:
                apply(outboxId, token, outboxMapper.markSent(outboxId, token, result.getProviderBizId()), "SENT");
                return;
            case RETRYABLE:
                handleRetryable(entry, result);
                return;
            case PERMANENT:
                apply(outboxId, token,
                        outboxMapper.markDead(outboxId, token, evidence("PERMANENT", result.getDetail())), "DEAD");
                return;
            case UNKNOWN:
            default:
                apply(outboxId, token,
                        outboxMapper.markManualCheck(outboxId, token, evidence("UNKNOWN", result.getDetail())),
                        "MANUAL_CHECK");
        }
    }

    private void handleRetryable(S1OutboxEntry entry, S1NoticeSendResult result) {
        String outboxId = entry.getOutboxId();
        long token = entry.tokenValue();
        int attempt = entry.retryValue() + 1;
        if (S1OutboxRetryPolicy.isExhausted(attempt, properties.getMaxAttempts())) {
            apply(outboxId, token,
                    outboxMapper.markDead(outboxId, token,
                            evidence("EXHAUSTED", result.getDetail() + "；已尝试 " + attempt + " 次")),
                    "DEAD");
            return;
        }
        LocalDateTime next = S1OutboxRetryPolicy.nextRetryAt(attempt, LocalDateTime.now(), properties.getJitterRatio());
        apply(outboxId, token,
                outboxMapper.reschedule(outboxId, token, attempt, next),
                "PENDING(第 " + attempt + " 次失败，" + next + " 重试)");
    }

    private void apply(String outboxId, long token, int affected, String target) {
        if (affected == 0) {
            // 租约已被别人接手或行已被人工处理：绝不能覆盖。
            log.warn("S1 outbox 回写落空（租约丢失或状态已变），放弃本次写回：outboxId={}，token={}，期望推进到 {}",
                    outboxId, token, target);
            return;
        }
        log.info("S1 outbox 状态推进：outboxId={}，token={} → {}", outboxId, token, target);
    }

    /**
     * 取消：只有 PENDING 可以取消。影响行数 0 → 409（已经在发或已终结）。
     */
    @Transactional(rollbackFor = Exception.class)
    public S1OutboxEntry cancel(String outboxId) {
        requireRow(outboxId);
        int affected = outboxMapper.cancel(outboxId);
        if (affected == 0) {
            throw new S1OutboxConflictException(
                    "当前通知不处于待发状态，不能取消：outboxId=" + outboxId + "（只有 PENDING 可取消）");
        }
        return outboxMapper.selectById(outboxId);
    }

    /**
     * 人工裁决。只有 MANUAL_CHECK 可裁决，且必须留下凭证。
     */
    @Transactional(rollbackFor = Exception.class)
    public S1OutboxEntry resolveManual(String outboxId, String action, String manualEvidence, String operatorId) {
        String normalizedAction = normalizeAction(action);
        String evidenceText = normalizedAction + "；operator=" + safe(operatorId) + "；" + negotiateEvidence(manualEvidence);
        S1OutboxEntry row = requireRow(outboxId);
        ensureStatus(row, S1OutboxStatus.MANUAL_CHECK, "人工裁决");

        int affected;
        if (ACTION_RETRY_ONCE.equals(normalizedAction)) {
            long expected = row.tokenValue();
            long next = expected + 1;
            affected = outboxMapper.resolveRetryOnce(outboxId, expected, next,
                    providerReqId(outboxId, next), evidenceText);
        } else {
            affected = outboxMapper.resolveAbandon(outboxId, evidenceText);
        }
        if (affected == 0) {
            throw new S1OutboxConflictException(
                    "人工裁决失败：通知状态已被他人改动，请重新查询后重试：outboxId=" + outboxId);
        }
        return outboxMapper.selectById(outboxId);
    }

    public S1OutboxEntry detail(String outboxId) {
        return requireRow(outboxId);
    }

    private S1OutboxEntry requireRow(String outboxId) {
        String key = outboxId == null ? null : outboxId.trim();
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("outboxId 不能为空");
        }
        S1OutboxEntry row = outboxMapper.selectById(key);
        if (row == null) {
            throw new S1OutboxNotFoundException(
                    "找不到该通知记录：" + key + "（若刚上线，请确认迁移件 migrate_s1_m3_exec_safety.sql 已执行）");
        }
        return row;
    }

    private static void ensureStatus(S1OutboxEntry row, String expected, String actionName) {
        if (!expected.equals(row.getStatus())) {
            throw new S1OutboxConflictException(
                    actionName + "只允许作用于 " + expected + " 行，当前为 " + row.getStatus()
                            + "：outboxId=" + row.getOutboxId());
        }
    }

    private static String normalizeAction(String action) {
        String value = action == null ? "" : action.trim().toUpperCase();
        if (ACTION_RETRY_ONCE.equals(value) || ACTION_ABANDON.equals(value)) {
            return value;
        }
        throw new IllegalArgumentException(
                "不支持的裁决动作：" + action + "（只接受 " + ACTION_RETRY_ONCE + " 或 " + ACTION_ABANDON + "）");
    }

    private static String negotiateEvidence(String manualEvidence) {
        if (manualEvidence != null && !manualEvidence.trim().isEmpty()) {
            return manualEvidence.trim();
        }
        throw new IllegalArgumentException("manual_evidence 必填：人工裁决必须留下为什么这样处理的凭证");
    }

    private static String evidence(String kind, String detail) {
        String suffix = detail == null || detail.isEmpty() ? "" : ":" + detail;
        return kind + suffix;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    /** {@code {outbox_id}:f{fencing_token}}：内部关联号，不是对 provider 的幂等承诺。 */
    public static String providerReqId(String outboxId, long fencingToken) {
        return outboxId + ":f" + fencingToken;
    }

    /** {@code {cus}:{wave}:{tpl}:{yyyymmdd}}：24h 去重窗口。 */
    public static String dedupeWindowKey(String cusCode, String waveCode, String templateCode, LocalDateTime now) {
        return safe(cusCode) + ":" + safe(waveCode) + ":" + safe(templateCode) + ":"
                + (now == null ? LocalDateTime.now() : now).format(DEDUPE_DATE);
    }
}
