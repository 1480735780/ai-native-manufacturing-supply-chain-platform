package com.zeroone.star.gateway.service.gateway;

import cn.hutool.json.JSONObject;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TokenExtendsValidateImplTest {

    private TokenExtendsValidateImpl service;
    private RedisTemplate<String, Object> redisTemplate;
    private ValueOperations<String, Object> valueOperations;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new TokenExtendsValidateImpl();
        redisTemplate = mock(RedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        ReflectionTestUtils.setField(service, "redisTemplate", redisTemplate);
    }

    @Test
    void normalUserStillUsesUsernameTokenKey() throws Exception {
        String token = token(new JSONObject().set("user_name", "zhangsan"));

        when(valueOperations.get("zhangsan:token")).thenReturn(token);
        assertFalse(service.isLogout(token));

        when(valueOperations.get("zhangsan:token")).thenReturn("other");
        assertTrue(service.isLogout(token));
    }

    @Test
    void serviceTokenUsesIndependentSlotAndJtiKey() throws Exception {
        String token = token(new JSONObject()
                .set("user_name", "agent-inspector")
                .set("token_use", "agent_auto_exec")
                .set("slot", "auto")
                .set("jti", "jti-1"));

        when(valueOperations.get("agent:tok:auto:jti-1")).thenReturn(token);
        assertFalse(service.isLogout(token));
        verify(valueOperations, never()).get("agent-inspector:token");
    }

    @Test
    void serviceTokenWithoutJtiFailsClosed() throws Exception {
        String token = token(new JSONObject()
                .set("user_name", "agent-inspector")
                .set("token_use", "agent_fallback_exec")
                .set("slot", "fallback"));

        assertTrue(service.isLogout(token));
        verify(valueOperations, never()).get("agent-inspector:token");
    }

    @Test
    void malformedTokenFailsClosed() {
        assertTrue(service.isLogout("not-a-jwt"));
    }

    private String token(JSONObject payload) throws Exception {
        JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(payload.toString()));
        jws.sign(new MACSigner("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        return jws.serialize();
    }
}
