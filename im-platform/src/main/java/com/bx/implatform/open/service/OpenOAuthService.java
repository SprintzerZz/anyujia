package com.bx.implatform.open.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bx.implatform.enums.ResultCode;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.open.config.OpenPlatformProperties;
import com.bx.implatform.open.entity.OpenOAuthClient;
import com.bx.implatform.open.entity.OpenOAuthCode;
import com.bx.implatform.open.entity.OpenOAuthToken;
import com.bx.implatform.open.mapper.OpenOAuthClientMapper;
import com.bx.implatform.open.mapper.OpenOAuthCodeMapper;
import com.bx.implatform.open.mapper.OpenOAuthTokenMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
@RequiredArgsConstructor
public class OpenOAuthService {

    public static final Map<String, String> SCOPE_DESCRIPTIONS = Map.of(
        "rent:profile.read", "读取你在 anyujia 的基础昵称与外部标识",
        "rent:contract.read", "读取你作为租客的电子租赁合同与条款（隐藏身份证/手机号）",
        "rent:house.read", "读取关联房源的价格、面积、配套与位置信息",
        "rent:chat.read", "读取你与房东的私聊文字记录（仅本人可见，排除已撤回与已删消息）",
        "rent:landlord_credit.read", "读取脱敏后的房东认证状态、有效举报统计与历史评价",
        "rent:appointment.read", "读取你的看房预约时间与状态",
        "rent:legal.invoke", "复用 anyujia 现有法律规则与法规库",
        "rent:events.subscribe", "允许在新合同待签/看房确认时向你的 Personal Agent 推送提醒"
    );

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final OpenOAuthClientMapper clientMapper;
    private final OpenOAuthCodeMapper codeMapper;
    private final OpenOAuthTokenMapper tokenMapper;
    private final OpenPlatformProperties properties;

    public Map<String, Object> buildAuthorizeConsent(String clientId, String redirectUri, String scope) {
        OpenOAuthClient client = requireActiveClient(clientId);
        validateRedirectUri(client, redirectUri);
        List<String> granted = resolveAllowedScopes(client, scope);

        List<Map<String, String>> scopeItems = granted.stream()
            .map(s -> Map.of("scope", s, "description", SCOPE_DESCRIPTIONS.getOrDefault(s, s)))
            .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("appName", "anyujia");
        result.put("clientId", client.getClientId());
        result.put("clientName", client.getClientName());
        result.put("redirectUri", redirectUri);
        result.put("scopes", scopeItems);
        result.put("privacyPromise", "仅向你本人授权的应用开放只读权限，严格脱敏身份证号与手机号，随时可一键撤销。");
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> approveAuthorization(
        Long userId,
        String clientId,
        String redirectUri,
        String scope,
        String codeChallenge,
        String codeChallengeMethod,
        String state
    ) {
        if (userId == null) {
            throw new GlobalException(ResultCode.NO_LOGIN);
        }
        OpenOAuthClient client = requireActiveClient(clientId);
        validateRedirectUri(client, redirectUri);
        List<String> granted = resolveAllowedScopes(client, scope);

        String codeValue = randomUrlToken(32);
        Date now = new Date();
        Date expiresAt = new Date(now.getTime() + properties.getCodeTtlSeconds() * 1000L);

        OpenOAuthCode entity = new OpenOAuthCode();
        entity.setCode(codeValue);
        entity.setClientId(client.getClientId());
        entity.setUserId(userId);
        entity.setScopes(String.join(" ", granted));
        entity.setRedirectUri(redirectUri);
        entity.setCodeChallenge(StrUtil.nullToEmpty(codeChallenge).trim());
        entity.setCodeChallengeMethod(StrUtil.isBlank(codeChallengeMethod) ? "S256" : codeChallengeMethod.trim());
        entity.setUsed(false);
        entity.setExpiresAt(expiresAt);
        entity.setCreatedTime(now);
        codeMapper.insert(entity);

        String sep = redirectUri.contains("?") ? "&" : "?";
        String callbackUrl = redirectUri + sep + "code=" + codeValue
            + (StrUtil.isNotBlank(state) ? "&state=" + state : "");

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("code", codeValue);
        res.put("expiresIn", properties.getCodeTtlSeconds());
        res.put("scopes", granted);
        res.put("redirectUrl", callbackUrl);
        return res;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> exchangeToken(
        String grantType,
        String clientId,
        String clientSecret,
        String code,
        String redirectUri,
        String codeVerifier,
        String refreshToken
    ) {
        OpenOAuthClient client = requireActiveClient(clientId);
        verifyClientSecret(client, clientSecret);

        if ("authorization_code".equals(grantType)) {
            if (StrUtil.isBlank(code)) {
                throw new GlobalException("缺少授权码 code");
            }
            OpenOAuthCode authCode = codeMapper.selectById(code.trim());
            if (authCode == null || !Objects.equals(authCode.getClientId(), client.getClientId())) {
                throw new GlobalException("授权码无效");
            }
            if (Boolean.TRUE.equals(authCode.getUsed()) || authCode.getExpiresAt().before(new Date())) {
                throw new GlobalException("授权码已使用或已过期");
            }
            if (StrUtil.isNotBlank(redirectUri) && !Objects.equals(authCode.getRedirectUri(), redirectUri.trim())) {
                throw new GlobalException("回调地址 redirect_uri 不匹配");
            }
            verifyPkce(authCode, codeVerifier);

            // Atomic single-use consumption prevents concurrent code replay
            int updated = codeMapper.update(
                null,
                new LambdaUpdateWrapper<OpenOAuthCode>()
                    .eq(OpenOAuthCode::getCode, authCode.getCode())
                    .eq(OpenOAuthCode::getUsed, false)
                    .set(OpenOAuthCode::getUsed, true)
            );
            if (updated == 0) {
                throw new GlobalException("授权码已被并发消费");
            }
            return issueTokenPair(client.getClientId(), authCode.getUserId(), authCode.getScopes());
        }

        if ("refresh_token".equals(grantType)) {
            if (StrUtil.isBlank(refreshToken)) {
                throw new GlobalException("缺少 refresh_token");
            }
            String refreshHash = sha256Hex(refreshToken.trim());
            OpenOAuthToken existing = tokenMapper.selectOne(
                new LambdaQueryWrapper<OpenOAuthToken>()
                    .eq(OpenOAuthToken::getRefreshTokenHash, refreshHash)
                    .eq(OpenOAuthToken::getClientId, client.getClientId())
                    .eq(OpenOAuthToken::getRevoked, false)
            );
            if (existing == null || existing.getRefreshExpiresAt().before(new Date())) {
                throw new GlobalException(ResultCode.INVALID_TOKEN);
            }
            int rotated = tokenMapper.update(
                null,
                new LambdaUpdateWrapper<OpenOAuthToken>()
                    .eq(OpenOAuthToken::getId, existing.getId())
                    .eq(OpenOAuthToken::getRevoked, false)
                    .set(OpenOAuthToken::getRevoked, true)
                    .set(OpenOAuthToken::getUpdatedTime, new Date())
            );
            if (rotated == 0) {
                throw new GlobalException(ResultCode.INVALID_TOKEN);
            }
            return issueTokenPair(existing.getClientId(), existing.getUserId(), existing.getScopes());
        }

        throw new GlobalException("不支持的 grant_type: " + grantType);
    }

    @Transactional(rollbackFor = Exception.class)
    public int revokeUserClient(Long userId, String clientId) {
        if (userId == null) {
            throw new GlobalException(ResultCode.NO_LOGIN);
        }
        LambdaUpdateWrapper<OpenOAuthToken> wrapper = new LambdaUpdateWrapper<OpenOAuthToken>()
            .eq(OpenOAuthToken::getUserId, userId)
            .eq(OpenOAuthToken::getRevoked, false)
            .set(OpenOAuthToken::getRevoked, true)
            .set(OpenOAuthToken::getUpdatedTime, new Date());
        if (StrUtil.isNotBlank(clientId)) {
            wrapper.eq(OpenOAuthToken::getClientId, clientId.trim());
        }
        return tokenMapper.update(null, wrapper);
    }

    public OpenAuthContext verifyAccessToken(String rawAccessToken) {
        if (StrUtil.isBlank(rawAccessToken)) {
            throw new GlobalException(ResultCode.INVALID_TOKEN);
        }
        String hash = sha256Hex(rawAccessToken.trim());
        OpenOAuthToken token = tokenMapper.selectOne(
            new LambdaQueryWrapper<OpenOAuthToken>()
                .eq(OpenOAuthToken::getAccessTokenHash, hash)
                .eq(OpenOAuthToken::getRevoked, false)
        );
        if (token == null || token.getAccessExpiresAt().before(new Date())) {
            throw new GlobalException(ResultCode.INVALID_TOKEN);
        }
        Set<String> scopeSet = Arrays.stream(StrUtil.nullToEmpty(token.getScopes()).split("\\s+"))
            .filter(StrUtil::isNotBlank)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        return new OpenAuthContext(token.getUserId(), token.getClientId(), scopeSet);
    }

    private Map<String, Object> issueTokenPair(String clientId, Long userId, String scopes) {
        String accessToken = "bxoa_" + randomUrlToken(36);
        String refreshToken = "bxor_" + randomUrlToken(36);
        Date now = new Date();
        Date accessExp = new Date(now.getTime() + properties.getAccessTokenTtlSeconds() * 1000L);
        Date refreshExp = new Date(now.getTime() + properties.getRefreshTokenTtlSeconds() * 1000L);

        OpenOAuthToken token = new OpenOAuthToken();
        token.setClientId(clientId);
        token.setUserId(userId);
        token.setScopes(scopes);
        token.setAccessTokenHash(sha256Hex(accessToken));
        token.setRefreshTokenHash(sha256Hex(refreshToken));
        token.setAccessExpiresAt(accessExp);
        token.setRefreshExpiresAt(refreshExp);
        token.setRevoked(false);
        token.setCreatedTime(now);
        token.setUpdatedTime(now);
        tokenMapper.insert(token);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("access_token", accessToken);
        res.put("refresh_token", refreshToken);
        res.put("token_type", "Bearer");
        res.put("expires_in", properties.getAccessTokenTtlSeconds());
        res.put("scope", scopes);
        res.put("external_user_id", "boxim_u_" + userId);
        return res;
    }

    private OpenOAuthClient requireActiveClient(String clientId) {
        if (StrUtil.isBlank(clientId)) {
            throw new GlobalException("缺少 client_id");
        }
        OpenOAuthClient client = clientMapper.selectOne(
            new LambdaQueryWrapper<OpenOAuthClient>()
                .eq(OpenOAuthClient::getClientId, clientId.trim())
                .eq(OpenOAuthClient::getStatus, 1)
        );
        if (client == null) {
            throw new GlobalException("未注册或已禁用的 OAuth 客户端");
        }
        return client;
    }

    private void validateRedirectUri(OpenOAuthClient client, String redirectUri) {
        if (StrUtil.isBlank(redirectUri)) {
            throw new GlobalException("缺少 redirect_uri");
        }
        Set<String> allowed = Arrays.stream(StrUtil.nullToEmpty(client.getRedirectUris()).split(","))
            .map(String::trim)
            .filter(StrUtil::isNotBlank)
            .collect(Collectors.toSet());
        if (!allowed.contains(redirectUri.trim())) {
            throw new GlobalException("非法的 redirect_uri");
        }
    }

    private List<String> resolveAllowedScopes(OpenOAuthClient client, String requestedScope) {
        Set<String> allowed = Arrays.stream(StrUtil.nullToEmpty(client.getAllowedScopes()).split("\\s+"))
            .filter(StrUtil::isNotBlank)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (StrUtil.isBlank(requestedScope)) {
            return new ArrayList<>(allowed);
        }
        List<String> granted = new ArrayList<>();
        for (String s : requestedScope.trim().split("\\s+")) {
            if (!allowed.contains(s)) {
                throw new GlobalException("客户端未获准申请权限范围: " + s);
            }
            if (!granted.contains(s)) {
                granted.add(s);
            }
        }
        if (granted.isEmpty()) {
            throw new GlobalException("至少需要申请一项权限范围");
        }
        return granted;
    }

    private void verifyClientSecret(OpenOAuthClient client, String providedSecret) {
        if (StrUtil.isBlank(providedSecret)) {
            throw new GlobalException("缺少 client_secret");
        }
        String stored = StrUtil.nullToEmpty(client.getClientSecret()).trim();
        byte[] providedBytes = providedSecret.trim().getBytes(StandardCharsets.UTF_8);
        byte[] storedBytes = stored.getBytes(StandardCharsets.UTF_8);
        byte[] hashedBytes = sha256Hex(providedSecret.trim()).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(providedBytes, storedBytes) && !MessageDigest.isEqual(hashedBytes, storedBytes)) {
            throw new GlobalException("client_secret 校验失败");
        }
    }

    private void verifyPkce(OpenOAuthCode authCode, String codeVerifier) {
        if (StrUtil.isBlank(authCode.getCodeChallenge())) {
            return;
        }
        if (StrUtil.isBlank(codeVerifier)) {
            throw new GlobalException("缺少 PKCE code_verifier");
        }
        String computed;
        if ("plain".equalsIgnoreCase(authCode.getCodeChallengeMethod())) {
            computed = codeVerifier.trim();
        } else {
            computed = base64UrlSha256(codeVerifier.trim());
        }
        if (!MessageDigest.isEqual(
            computed.getBytes(StandardCharsets.UTF_8),
            authCode.getCodeChallenge().getBytes(StandardCharsets.UTF_8)
        )) {
            throw new GlobalException("PKCE 校验失败");
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String base64UrlSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String randomUrlToken(int byteLen) {
        byte[] buf = new byte[byteLen];
        SECURE_RANDOM.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }
}
