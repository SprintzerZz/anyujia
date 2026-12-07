package com.bx.implatform.config;

import com.boxim.legal.core.config.*;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.exception.GlobalException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Enable only after the Legal schema has been installed. */
@Configuration
@ConditionalOnProperty(name = "legal.enabled", havingValue = "true")
@ComponentScan("com.boxim.legal")
@MapperScan("com.boxim.legal.core.mapper")
@EnableConfigurationProperties({LegalAiProperties.class, LegalDocumentProperties.class, LegalMemoryProperties.class})
@EnableAsync
@RequiredArgsConstructor
public class LegalIntegrationConfig implements WebMvcConfigurer {
    private final RentRoleChecker roles;
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                UserSession session = (UserSession) request.getAttribute("session");
                if (session == null) throw new GlobalException("请先登录");
                // Identity headers from the old gateway are replaced by verified Box IM identity.
                request.setAttribute("userId", session.getUserId());
                request.setAttribute("userType", 1);
                request.setAttribute("userFrom", roles.isAdmin(session.getUserId()) ? "sys" : "app");
                return true;
            }
        }).addPathPatterns("/legal/**").order(100);
    }
}
