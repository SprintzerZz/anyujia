package com.bx.implatform.util;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.HMac;
import cn.hutool.crypto.digest.HmacAlgorithm;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.alibaba.fastjson.JSON;
import com.bx.implatform.config.props.OfflinePushProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调用 URL 化的 uniCloud 云函数下发 uni-push 2.0 通知。
 * 云函数地址可被公网访问，所以请求带时间戳和 HMAC 签名，云函数校验通过才会推送
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UniPushClient {

    /**
     * uni-push 单次请求最多 500 个 cid
     */
    public static final int MAX_CIDS_PER_REQUEST = 500;

    private final OfflinePushProperties properties;

    public boolean push(List<String> cids, String title, String content, Map<String, Object> payload,
                        String requestId) {
        if (StrUtil.isBlank(properties.getUrl()) || StrUtil.isBlank(properties.getSecret())) {
            log.warn("离线推送未配置 im.push.url / im.push.secret，跳过");
            return false;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cids", cids);
        body.put("title", title);
        body.put("content", content);
        body.put("payload", payload);
        body.put("requestId", requestId);
        String json = JSON.toJSONString(body);
        String timestamp = String.valueOf(System.currentTimeMillis());
        HMac hmac = new HMac(HmacAlgorithm.HmacSHA256, properties.getSecret().getBytes(StandardCharsets.UTF_8));
        String sign = hmac.digestHex(timestamp + "\n" + json);
        try (HttpResponse response = HttpRequest.post(properties.getUrl())
                .header("Content-Type", "application/json")
                .header("X-Im-Timestamp", timestamp)
                .header("X-Im-Sign", sign)
                .body(json)
                .timeout(properties.getTimeoutMs())
                .execute()) {
            if (!response.isOk()) {
                log.warn("离线推送失败,status:{},body:{}", response.getStatus(), StrUtil.maxLength(response.body(), 200));
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("离线推送异常,requestId:{}", requestId, e);
            return false;
        }
    }
}
