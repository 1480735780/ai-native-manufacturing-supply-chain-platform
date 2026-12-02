package com.zeroone.star.msgmw.s1.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <p>用 HTTP 调 {@code wms-j2-message} 的 {@code POST /message/s1/send}。</p>
 *
 * <p>失败分类的原则：<b>只有"对端明确回了 4xx"才算 PERMANENT</b>。连接被拒、5xx 是 Unavailable（重试有意义）；
 * <b>读超时</b>必须归 Undetermined——请求可能已经到达 provider，重发就是重复发短信。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "s1.notice.sender", name = "mode", havingValue = "http")
public class RestTemplateMessageClient implements S1MessageClient {

    private final RestTemplate restTemplate;

    private final S1NoticeSenderProperties properties;

    private final ObjectMapper objectMapper;

    public RestTemplateMessageClient(S1NoticeSenderProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeoutMs());
        factory.setReadTimeout(properties.getReadTimeoutMs());
        this.restTemplate = new RestTemplate(factory);
    }

    @Override
    public Receipt send(Envelope envelope) {
        String url = trimTrailingSlash(properties.getBaseUrl()) + "/message/s1/send";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channel", envelope.getChannel());
        body.put("recipient", envelope.getRecipient());
        body.put("templateCode", envelope.getTemplateCode());
        body.put("subject", envelope.getSubject());
        body.put("text", envelope.getText());
        body.put("params", envelope.getParams());
        body.put("providerReqId", envelope.getProviderReqId());
        body.put("outboxId", envelope.getOutboxId());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (properties.getServiceToken() != null && !properties.getServiceToken().trim().isEmpty()) {
            headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getServiceToken().trim());
        }
        try {
            ResponseEntity<String> response =
                    restTemplate.postForEntity(url, new HttpEntity<>(body, headers), String.class);
            JsonNode root = objectMapper.readTree(response.getBody() == null ? "{}" : response.getBody());
            JsonNode data = root.path("data");
            return new Receipt(text(data.path("providerReqId"), envelope.getProviderReqId()),
                    text(data.path("providerBizId"), null));
        } catch (HttpClientErrorException ex) {
            throw new Rejected("对端拒绝：" + ex.getRawStatusCode() + " " + shorten(ex.getResponseBodyAsString()));
        } catch (HttpServerErrorException ex) {
            throw new Unavailable("对端不可用：" + ex.getRawStatusCode(), ex);
        } catch (ResourceAccessException ex) {
            if (isReadTimeout(ex)) {
                throw new Undetermined("读超时，无法确认是否已发出：" + ex.getMessage(), ex);
            }
            throw new Unavailable("连接失败：" + ex.getMessage(), ex);
        } catch (Exception ex) {
            throw new Undetermined("响应无法解析：" + ex.getMessage(), ex);
        }
    }

    private static boolean isReadTimeout(ResourceAccessException ex) {
        Throwable cause = ex.getCause();
        return cause instanceof SocketTimeoutException
                && cause.getMessage() != null
                && cause.getMessage().toLowerCase().contains("read");
    }

    private static String trimTrailingSlash(String base) {
        String value = base == null ? "" : base.trim();
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String text(JsonNode node, String fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        String value = node.asText();
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String shorten(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 200 ? body : body.substring(0, 200) + "...";
    }
}
