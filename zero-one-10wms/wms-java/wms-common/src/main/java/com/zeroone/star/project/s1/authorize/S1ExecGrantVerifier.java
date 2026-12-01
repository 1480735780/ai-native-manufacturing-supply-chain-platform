package com.zeroone.star.project.s1.authorize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeroone.star.project.s1.event.S1CanonicalJson;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 专用 S1 ExecGrant 验签器。严禁复用 RS256/MD5 的 JwtComponent。 */
@Component
public class S1ExecGrantVerifier {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final String ISSUER = "wms-agent-s1";
    private static final String AUDIENCE = "wms-s1-exec";
    private static final long TOKEN_TTL_SECONDS = 60L;

    private final S1ExecGrantProperties properties;
    private final Clock clock;

    @Autowired
    public S1ExecGrantVerifier(S1ExecGrantProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public S1ExecGrantVerifier(S1ExecGrantProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public S1ExecGrantClaims verify(
            String token,
            String expectedActionCode,
            String warehouse,
            Collection<String> cusCodes,
            Collection<String> entityIds) {
        try {
            return verifyInternal(token, expectedActionCode, warehouse, cusCodes, entityIds);
        } catch (S1ExecGrantException e) {
            throw e;
        } catch (Exception e) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 验签失败：" + e.getClass().getSimpleName());
        }
    }

    private S1ExecGrantClaims verifyInternal(
            String token,
            String expectedActionCode,
            String warehouse,
            Collection<String> cusCodes,
            Collection<String> entityIds) throws Exception {
        if (token == null || token.trim().isEmpty() || token.length() > 8192) {
            throw S1ExecGrantException.forbidden("缺少有效的 X-S1-Exec-Grant");
        }
        if (expectedActionCode == null || expectedActionCode.trim().isEmpty()) {
            throw S1ExecGrantException.forbidden("端点未声明 ExecGrant action_code");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 格式非法");
        }
        JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        if (!"HS256".equals(header.path("alg").asText())
                || !"JWT".equals(header.path("typ").asText())) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 算法或类型非法");
        }
        String kid = header.path("kid").asText();
        String secret = selectSecret(kid);
        byte[] expectedSignature = sign(parts[0] + "." + parts[1], secret);
        byte[] actualSignature = Base64.getUrlDecoder().decode(parts[2]);
        if (!MessageDigest.isEqual(expectedSignature, actualSignature)) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 签名不匹配");
        }

        JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        if (!ISSUER.equals(payload.path("iss").asText())
                || !AUDIENCE.equals(payload.path("aud").asText())) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant issuer/audience 不匹配");
        }
        long now = clock.instant().getEpochSecond();
        long iat = payload.path("iat").asLong();
        long exp = payload.path("exp").asLong();
        if (iat <= 0 || exp - iat != TOKEN_TTL_SECONDS || iat > now || exp <= now) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 已过期或时间窗非法");
        }
        String executionId = requiredText(payload, "execution_id", 40);
        String actionCode = requiredText(payload, "action_code", 48);
        String tokenWarehouse = requiredText(payload, "warehouse", 64);
        String jti = requiredText(payload, "jti", 64);
        if (!expectedActionCode.trim().equals(actionCode)) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant action_code 不匹配");
        }
        List<String> tokenCusCodes = textArray(payload.path("cus_codes"), "cus_codes");
        List<String> tokenEntityIds = textArray(payload.path("entity_ids"), "entity_ids");
        List<String> expectedCusCodes = S1ExecGrantScope.normalizeForVerify(cusCodes, "cusCodes");
        List<String> expectedEntityIds = S1ExecGrantScope.normalizeForVerify(entityIds, "entityIds");
        if (!tokenWarehouse.equals(warehouse == null ? "" : warehouse.trim())
                || !tokenCusCodes.equals(expectedCusCodes)
                || !tokenEntityIds.equals(expectedEntityIds)) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 范围与请求不一致");
        }
        String expectedHash = S1ExecGrantScope.hash(tokenWarehouse, tokenCusCodes, tokenEntityIds);
        String actualHash = requiredText(payload, "target_scope_hash", 64);
        if (!MessageDigest.isEqual(
                expectedHash.getBytes(StandardCharsets.UTF_8),
                actualHash.getBytes(StandardCharsets.UTF_8))) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant target_scope_hash 不匹配");
        }
        return new S1ExecGrantClaims(
                executionId, actionCode, tokenWarehouse, tokenCusCodes, tokenEntityIds,
                actualHash, jti, iat, exp);
    }

    private String selectSecret(String kid) {
        if (kid == null || kid.trim().isEmpty()) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 缺少 kid");
        }
        String secret;
        if (kid.equals(properties.getCurrentKid())) {
            secret = properties.getCurrentSecret();
        } else if (kid.equals(properties.getPreviousKid())) {
            secret = properties.getPreviousSecret();
        } else {
            throw S1ExecGrantException.forbidden("S1 ExecGrant kid 未知");
        }
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 密钥未配置或长度不足");
        }
        return secret;
    }

    private static byte[] sign(String input, String secret) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
        return mac.doFinal(input.getBytes(StandardCharsets.US_ASCII));
    }

    private static String requiredText(JsonNode payload, String field, int maxLength) {
        JsonNode value = payload.path(field);
        if (!value.isTextual() || value.asText().trim().isEmpty()
                || value.asText().trim().length() > maxLength) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 字段非法：" + field);
        }
        return value.asText().trim();
    }

    private static List<String> textArray(JsonNode node, String field) {
        if (!node.isArray()) {
            throw S1ExecGrantException.forbidden("S1 ExecGrant 字段必须是数组：" + field);
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || item.asText().trim().isEmpty()) {
                throw S1ExecGrantException.forbidden("S1 ExecGrant 数组元素非法：" + field);
            }
            values.add(item.asText().trim());
        }
        Collections.sort(values);
        List<String> unique = new ArrayList<>();
        for (String value : values) {
            if (unique.isEmpty() || !unique.get(unique.size() - 1).equals(value)) {
                unique.add(value);
            }
        }
        return unique;
    }
}
