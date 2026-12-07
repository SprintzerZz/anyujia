package com.bx.implatform.open.interceptor;

import cn.hutool.core.util.StrUtil;
import com.bx.implatform.enums.ResultCode;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.open.service.OpenAuthContext;
import com.bx.implatform.open.service.OpenOAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
@RequiredArgsConstructor
public class OpenOAuthInterceptor implements HandlerInterceptor {

    public static final String ATTR_OPEN_AUTH = "OPEN_AUTH_CTX";

    private final OpenOAuthService oauthService;

    @Override
    public boolean preHandle(
        @NotNull HttpServletRequest request,
        @NotNull HttpServletResponse response,
        @NotNull Object handler
    ) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        String authHeader = request.getHeader("Authorization");
        if (StrUtil.isBlank(authHeader) || !authHeader.startsWith("Bearer ")) {
            throw new GlobalException(ResultCode.INVALID_TOKEN);
        }
        String rawToken = authHeader.substring("Bearer ".length()).trim();
        OpenAuthContext ctx = oauthService.verifyAccessToken(rawToken);

        RequireOpenScopes required = method.getMethodAnnotation(RequireOpenScopes.class);
        if (required != null) {
            for (String scope : required.value()) {
                if (!ctx.hasScope(scope)) {
                    throw new GlobalException(403, "缺少必要授权范围: " + scope);
                }
            }
        }
        request.setAttribute(ATTR_OPEN_AUTH, ctx);
        return true;
    }
}
