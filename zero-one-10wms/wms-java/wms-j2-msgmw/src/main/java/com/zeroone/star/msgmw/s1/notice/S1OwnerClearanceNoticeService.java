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
 * 描述：OWNER_CLEARANCE_NOTICE 的入队服务——把「货主放行结果要通知出去」写进 Outbox。
 * </p>
 *
 * <p>
 * 与 {@link S1CustomerNoticeService} 共用一张表、一套状态机，但**动作码、去重维度、主键前缀都不同**：
 * 客户通知按「客户 × 波次 × 模板 × 日」去重，货主放行按「货主 × 单据 × 日」去重。两者混用同一个键，
 * 会在「同一客户同一天既收到到货通知又收到放行通知」时互相顶掉。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@Service
public class S1OwnerClearanceNoticeService {

    private static final Logger LOGGER = LoggerFactory.getLogger(S1OwnerClearanceNoticeService.class);

    /** 动作码：与 CUSTOMER_NOTICE 必须不同，否则票据范围无法区分这两件事。 */
    public static final String ACTION_CODE = "OWNER_CLEARANCE_NOTICE";

    /** 主键前缀：`OCN-` + 36 位哈希 = 40 字符，与 `outbox_id VARCHAR(40)` 对齐。 */
    private static final String OUTBOX_ID_PREFIX = "OCN-";

    private static final String STAGE_DRY_RUN = "M3_DRY_RUN_NO_WRITE";

    private static final String STAGE_ENQUEUED = "M3_ENQUEUED";

    private static final DateTimeFormatter DEDUPE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final S1OutboxMapper outboxMapper;

    private final ObjectMapper objectMapper;

    private final boolean writeEnabled;

    public S1OwnerClearanceNoticeService(S1OutboxMapper outboxMapper, ObjectMapper objectMapper,
                                         @Value("${s1.m3.write-enabled:false}") boolean writeEnabled) {
        this.outboxMapper = outboxMapper;
        this.objectMapper = objectMapper;
        this.writeEnabled = writeEnabled;
    }

    public S1CustomerNoticeVO notify(S1CustomerNoticeRequest request, S1ExecGrantClaims claims) {
        if (claims == null) {
            throw S1AuthorizationException.forbidden("OWNER_CLEARANCE_NOTICE 需要一次性执行票据");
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
                        "货主放行通知入队冲突但读不到既有记录：dedupe=" + dedupeWindowKey + "，outbox=" + outboxId);
            }
            LOGGER.info("[OWNER_CLEARANCE_NOTICE] 命中当日去重窗口，复用既有通知：outboxId={}，dedupe={}",
                    existing.getOutboxId(), dedupeWindowKey);
            return buildVo(request, claims, existing.getOutboxId(), dedupeWindowKey, idempotencyKey,
                    existing.getStatus(), true, true, STAGE_ENQUEUED);
        }

        return buildVo(request, claims, outboxId, dedupeWindowKey, idempotencyKey,
                entry.getStatus(), false, true, STAGE_ENQUEUED);
    }

    /**
     * 当日去重键：`{cus}:{wave}:{tpl}:{yyyymmdd}`。
     *
     * <p>形状与客户通知相同是刻意的——两者共用 `uk_outbox_dedupe`，形状不同会让唯一键索引失去可比性；
     * 真正把它们分开的是 `templateCode`（例如 `CLEARANCE_DONE` 与 `ARRIVAL_NOTICE`）。</p>
     */
    public static String dedupeWindowKey(S1CustomerNoticeRequest request) {
        return request.getCusCode() + ":" + request.getWaveId() + ":" + request.getTemplateCode()
                + ":" + LocalDate.now().format(DEDUPE_DATE);
    }

    public static String outboxId(String idempotencyKey) {
        String digest = S1CanonicalJson.sha256Hex("OWNER_CLEARANCE_NOTICE:" + idempotencyKey);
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
            throw new IllegalArgumentException("OWNER_CLEARANCE_NOTICE 缺少 stepSeq");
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
            throw new IllegalArgumentException("OWNER_CLEARANCE_NOTICE 缺少必填字段：" + field);
        }
    }
}
