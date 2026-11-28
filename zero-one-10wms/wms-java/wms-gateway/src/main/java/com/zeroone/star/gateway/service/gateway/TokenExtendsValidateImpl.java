package com.zeroone.star.gateway.service.gateway;

import cn.hutool.json.JSONObject;
import com.nimbusds.jose.JWSObject;
import com.zeroone.cloud.starter.gateway.service.TokenExtendsValidate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.text.ParseException;
import java.util.Objects;

/**
 * <p>
 * 描述：这里实现注销凭证校验处理
 * </p>
 * <p>版权：&copy;01星球</p>
 * <p>地址：01星球总部</p>
 * @author 阿伟学长
 * @version 1.0.0
 */
@Service
public class TokenExtendsValidateImpl implements TokenExtendsValidate {

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;
    private static final String LOGIN_TOKEN = "token";

    @Override
    public boolean isLogout(String token) {
        try {
            JWSObject jwsObject = JWSObject.parse(token);
            JSONObject jsonObject = new JSONObject(jwsObject.getPayload().toString());
            String slot = jsonObject.getStr("slot");
            String jti = jsonObject.getStr("jti");
            if (StringUtils.hasText(slot) && StringUtils.hasText(jti)) {
                return !Objects.equals(redisTemplate.opsForValue().get("agent:tok:" + slot + ":" + jti), token);
            }
            String tokenUse = jsonObject.getStr("token_use");
            if (StringUtils.hasText(tokenUse) && tokenUse.startsWith("agent_")) {
                return true;
            }
            String username = jsonObject.getStr("user_name");
            return !Objects.equals(redisTemplate.opsForValue().get(username + ":" + LOGIN_TOKEN), token);
        } catch (ParseException e) {
            return true;
        }
    }
}
