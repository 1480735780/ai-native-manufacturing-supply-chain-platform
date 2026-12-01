package com.zeroone.star.msgmw.s1.notice;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeroone.star.msgmw.s1.outbox.S1OutboxEntry;
import com.zeroone.star.msgmw.s1.outbox.S1OutboxMapper;
import com.zeroone.star.project.s1.authorize.S1AuthorizationException;
import com.zeroone.star.project.s1.authorize.S1ExecGrantClaims;
import com.zeroone.star.project.s1.event.S1CanonicalJson;
import com.zeroone.star.project.s1.idempotency.S1IdempotencyKeys;
import com.zeroone.star.project.s1.idempotency.S1TerminalFailureException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.TreeSet;

/**
 * <p>
 * 描述：CUSTOMER_NOTICE 的入队服务——把「要通知客户」写进 {@code s1_notice_outbox}。
 * </p>
 *
 * <p>
 * 这一片补的是 Outbox 的**入队侧**：在此之前 {@code s1_notice_outbox} 只有状态机更新、
 * 没有插入语句，等于一个永远收不到信件的邮筒。
 * </p>
 *
 * <p>
 * 入队不是发信：真正的发送由 {@code S1OutboxWorker} 用租约与栅栏号去做。两者分开的理由是
 * 「通知这件事不能因为短信网关超时而回滚一笔已经成立的库存动作」。
 * 也正因如此，24 小时去重键必须在这里落地——worker 侧只能看到已经被允许入队的行。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1CustomerNoticeService {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1CustomerNoticeService.class);

    /** 动作码：票据里必须写这一个。 */
    public static final String ACTION_CODE = "CUSTOMER_NOTICE";

    /** 出队主键前缀；后面接 34 位哈希，合计 40 字符，与列宽一致。 */
    private static final String OUTBOX_ID_PREFIX = "S1MSG-";

    private static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";

    private static final String STAGE_ENQUEUED = "M3_ENQUEUED";

    private static final DateTimeFormatter DEDUPE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final S1OutboxMapper outboxMapper;

    private final ObjectMapper objectMapper;

    private final boolean writeEnabled;

    public S1CustomerNoticeService(S1OutboxMapper outboxMapper, ObjectMapper objectMapper,
                                   @Value("${s1.m3.write-enabled:false}") boolean writeEnabled) {
        this.outboxMapper = outboxMapper;
        this.objectMapper = objectMapper;
        this.writeEnabled = writeEnabled;
    }

    public S1CustomerNoticeVO notify(S1CustomerNoticeRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("CUSTOMER_NOTICE 需要一次性执行票据：没有票据就没有这次通知");
        }
        validate(request);
        verifyClaimsScope(request, claims);

        String idempotencyKey = S1IdempotencyKeys.forwardKey(request.getExecutionId(), request.getStepSeq());
        String dedupeWindowKey = dedupeWindowKey(request);
        String outboxId = outboxId(idempotencyKey);

        if (!writeEnabled) {
            return buildVo(request, claims, outboxId, dedupeWindowKey, idempotencyKey,
                    "PLANNED", false, false, STAGE_DRY_RUN);
        }

        S1OutboxEntry entry = toEntry(request, outboxId, idempotencyKey, dedupeWindowKey);
        try {
            outboxMapper.insert(entry);
        } catch (DuplicateKeyException duplicate) {
            S1OutboxEntry existing = outboxMapper.selectByDedupeWindowKey(dedupeWindowKey);
            if (existing == null) {
                existing = outboxMapper.selectById(outboxId);
            }
            if (existing == null) {
                throw new S1TerminalFailureException("NOTICE_ENQUEUE_CONFLICT",
                        "通知入队冲突但读不到既有记录：dedupe=" + dedupeWindowKey + "，outbox=" + outboxId);
            }
            LOGGER.info("[CUSTOMER_NOTICE] 命中 24h 去重窗口，复用既有通知：outboxId={}，dedupe={}",
                    existing.getOutboxId(), dedupeWindowKey);
            return buildVo(request, claims, existing.getOutboxId(), dedupeWindowKey, idempotencyKey,
                    existing.getStatus(), true, true, STAGE_ENQUEUED);
        }

        return buildVo(request, claims, outboxId, dedupeWindowKey, idempotencyKey,
                entry.getStatus(), false, true, STAGE_ENQUEUED);
    }

    /** 24h 业务去重键：`{cus}:{wave}:{tpl}:{yyyymmdd}`（设计文档 §6.3 契约 2 的原文形状）。 */
    public static String dedupeWindowKey(S1CustomerNoticeRequest request) {
        return request.getCusCode() + ":" + request.getWaveId() + ":" + request.getTemplateCode()
                + ":" + LocalDate.now().format(DEDUPE_DATE);
    }

    /** 出队主键由幂等键决定：同一执行步骤重试得到同一行，而不是两行。 */
    public static String outboxId(String idempotencyKey) {
        String digest = S1CanonicalJson.sha256Hex(idempotencyKey);
        return OUTBOX_ID_PREFIX + digest.substring(0, 40 - OUTBOX_ID_PREFIX.length());
    }

    private S1OutboxEntry toEntry(S1CustomerNoticeRequest request, String outboxId,
                                  String idempotencyKey, String dedupeWindowKey) {
        S1OutboxEntry entry = new S1OutboxEntry();
        entry.setOutboxId(outboxId);
        entry.setIdempotencyKey(idempotencyKey);
        entry.setDedupeWindowKey(dedupeWindowKey);
        entry.setExecutionId(request.getExecutionId());
        entry.setCusCode(request.getCusCode());
        entry.setChannel(request.getChannel());
        entry.setTemplateCode(request.getTemplateCode());
        entry.setPayloadJson(serializePayload(request));
        entry.setStatus("PENDING");
        return entry;
    }

    private String serializePayload(S1CustomerNoticeRequest request) {
        Object payload = request.getPayload() == null ? Collections.emptyMap() : request.getPayload();
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("通知载荷无法序列化：" + error.getOriginalMessage(), error);
        }
    }

    private S1CustomerNoticeVO buildVo(S1CustomerNoticeRequest request, S1ExecGrantClaims claims,
                                       String outboxId, String dedupeWindowKey, String idempotencyKey,
                                       String status, boolean deduped, boolean executed, String stage) {
        S1CustomerNoticeVO vo = new S1CustomerNoticeVO();
        vo.setActionCode(ACTION_CODE);
        vo.setExecutionId(request.getExecutionId());
        vo.setJti(claims.getJti());
        vo.setWarehouse(request.getWarehouse());
        vo.setCusCode(request.getCusCode());
        vo.setOutboxId(outboxId);
        vo.setStatus(status);
        vo.setDedupeWindowKey(dedupeWindowKey);
        vo.setIdempotencyKey(idempotencyKey);
        vo.setDeduped(deduped);
        vo.setExecuted(executed);
        vo.setDryRun(!executed);
        vo.setStage(stage);
        return vo;
    }

    private void validate(S1CustomerNoticeRequest request) {
        requireText(request.getExecutionId(), "executionId");
        requireText(request.getWarehouse(), "warehouse");
        requireText(request.getCusCode(), "cusCode");
        requireText(request.getWaveId(), "waveId");
        requireText(request.getChannel(), "channel");
        requireText(request.getTemplateCode(), "templateCode");
        if (request.getStepSeq() == null) {
            throw new IllegalArgumentException("CUSTOMER_NOTICE 缺少 stepSeq");
        }
    }

    private void verifyClaimsScope(S1CustomerNoticeRequest request, S1ExecGrantClaims claims) {
        if (!ACTION_CODE.equals(claims.getActionCode())) {
            throw S1AuthorizationException.forbidden("票据动作码不匹配：期望 " + ACTION_CODE
                    + "，实际 " + claims.getActionCode());
        }
        if (claims.getWarehouse() != null && !claims.getWarehouse().trim().isEmpty()
                && !claims.getWarehouse().equals(request.getWarehouse())) {
            throw S1AuthorizationException.forbidden("仓库超出票据范围：" + request.getWarehouse());
        }
        if (claims.getCusCodes() != null && !claims.getCusCodes().isEmpty()
                && !new TreeSet<String>(claims.getCusCodes()).contains(request.getCusCode())) {
            throw S1AuthorizationException.forbidden("货主超出票据范围：" + request.getCusCode());
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("CUSTOMER_NOTICE 缺少必填字段：" + field);
        }
    }
}
