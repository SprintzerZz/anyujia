package com.bx.implatform.open.controller;

import com.bx.implatform.open.service.OpenOAuthService;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.session.SessionContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@Tag(name = "开放平台 OAuth2")
@RestController
@RequestMapping("/open/oauth")
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
@RequiredArgsConstructor
public class OpenOAuthController {

    private final OpenOAuthService oauthService;

    @GetMapping("/authorize")
    @Operation(summary = "获取授权确认页元数据")
    public Result<Map<String, Object>> authorize(
        @RequestParam("client_id") String clientId,
        @RequestParam("redirect_uri") String redirectUri,
        @RequestParam(value = "scope", required = false) String scope
    ) {
        return ResultUtils.success(oauthService.buildAuthorizeConsent(clientId, redirectUri, scope));
    }

    @GetMapping(value = "/consent", produces = MediaType.TEXT_HTML_VALUE)
    @Operation(summary = "anyujia 移动端 H5 授权确认页（浏览器兜底）")
    public ResponseEntity<String> consentPage(
        @RequestParam("client_id") String clientId,
        @RequestParam("redirect_uri") String redirectUri,
        @RequestParam(value = "scope", required = false, defaultValue = "") String scope,
        @RequestParam(value = "code_challenge", required = false, defaultValue = "") String codeChallenge,
        @RequestParam(value = "code_challenge_method", required = false, defaultValue = "S256") String codeChallengeMethod,
        @RequestParam(value = "state", required = false, defaultValue = "") String state
    ) {
        oauthService.buildAuthorizeConsent(clientId, redirectUri, scope);
        String html = """
            <!doctype html><html lang="zh-CN"><head><meta charset="utf-8"/>
            <meta name="viewport" content="width=device-width,initial-scale=1"/>
            <title>anyujia 授权确认</title>
            <style>
            body{font-family:system-ui,-apple-system,sans-serif;background:#f4f7f5;margin:0;padding:20px;color:#1f2937}
            .card{max-width:440px;margin:16px auto;background:#fff;border-radius:16px;padding:22px;box-shadow:0 6px 24px rgba(0,0,0,.08)}
            h2{margin:0 0 6px;color:#059669} .sub{color:#6b7280;font-size:13px;margin-bottom:16px}
            input{width:100%;box-sizing:border-box;padding:11px;margin:6px 0;border:1px solid #d1d5db;border-radius:10px;font-size:14px}
            button{width:100%;padding:12px;margin-top:12px;background:#059669;color:#fff;border:none;border-radius:10px;font-size:15px;font-weight:600;cursor:pointer}
            .msg{margin-top:10px;font-size:13px;color:#dc2626} .tip{background:#ecfdf5;padding:10px 12px;border-radius:10px;font-size:12px;color:#065f46;margin:12px 0}
            </style></head><body><div class="card">
            <h2>anyujia 开放授权</h2>
            <div class="sub">Personal Agent 请求以<strong>只读权限</strong>读取你的合同、房源与脱敏房东信用用于法律风控分析。</div>
            <div class="tip">隐私承诺：严禁泄露身份证号与手机号原值，绝不会替你发消息或签合同，随时可一键撤销。</div>
            <input id="u" placeholder="anyujia 用户名"/>
            <input id="p" type="password" placeholder="anyujia 密码"/>
            <button onclick="doAuth()">登录并同意只读授权给 Personal Agent</button>
            <div id="m" class="msg"></div>
            </div><script>
            const qs = new URLSearchParams(location.search);
            async function doAuth(){
              const m = document.getElementById('m'); m.textContent = '正在验证登录...';
              const lr = await fetch('/login',{method:'POST',headers:{'Content-Type':'application/json'},
                body:JSON.stringify({terminal:1,userName:document.getElementById('u').value.trim(),password:document.getElementById('p').value})});
              const lj = await lr.json();
              if(lj.code!==200 || !lj.data || !lj.data.accessToken){ m.textContent='登录失败: '+(lj.message||'请检查账号密码'); return; }
              m.textContent = '正在签发一次性授权码...';
              const ar = await fetch('/open/oauth/approve',{method:'POST',
                headers:{'Content-Type':'application/json','accessToken':lj.data.accessToken},
                body:JSON.stringify({clientId:qs.get('client_id'),redirectUri:qs.get('redirect_uri'),
                  scope:qs.get('scope')||'',codeChallenge:qs.get('code_challenge')||'',
                  codeChallengeMethod:qs.get('code_challenge_method')||'S256',state:qs.get('state')||''})});
              const aj = await ar.json();
              if(aj.code!==200 || !aj.data || !aj.data.redirectUrl){ m.textContent='授权失败: '+(aj.message||'未知错误'); return; }
              m.style.color='#059669'; m.textContent='授权成功，正在跳回 Personal Agent...';
              location.href = aj.data.redirectUrl;
            }</script></body></html>
            """;
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(html);
    }

    @PostMapping("/approve")
    @Operation(summary = "登录用户确认授权并签发一次性 PKCE 授权码")
    public Result<Map<String, Object>> approve(@RequestBody ApproveReq req) {
        Long userId = SessionContext.getSession().getUserId();
        return ResultUtils.success(
            oauthService.approveAuthorization(
                userId,
                req.getClientId(),
                req.getRedirectUri(),
                req.getScope(),
                req.getCodeChallenge(),
                req.getCodeChallengeMethod(),
                req.getState()
            )
        );
    }

    @PostMapping("/token")
    @Operation(summary = "使用授权码或 refresh_token 换取访问令牌")
    public Result<Map<String, Object>> token(@RequestBody TokenReq req) {
        return ResultUtils.success(
            oauthService.exchangeToken(
                req.getGrantType(),
                req.getClientId(),
                req.getClientSecret(),
                req.getCode(),
                req.getRedirectUri(),
                req.getCodeVerifier(),
                req.getRefreshToken()
            )
        );
    }

    @PostMapping("/revoke")
    @Operation(summary = "登录用户一键撤销授权")
    public Result<Map<String, Object>> revoke(@RequestParam(value = "client_id", required = false) String clientId) {
        Long userId = SessionContext.getSession().getUserId();
        int count = oauthService.revokeUserClient(userId, clientId);
        return ResultUtils.success(Map.of("revokedCount", count));
    }

    @Data
    public static class ApproveReq {
        private String clientId;
        private String redirectUri;
        private String scope;
        private String codeChallenge;
        private String codeChallengeMethod;
        private String state;
    }

    @Data
    public static class TokenReq {
        private String grantType;
        private String clientId;
        private String clientSecret;
        private String code;
        private String redirectUri;
        private String codeVerifier;
        private String refreshToken;
    }
}
