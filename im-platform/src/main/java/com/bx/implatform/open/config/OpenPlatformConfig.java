package com.bx.implatform.open.config;

import com.bx.implatform.open.interceptor.OpenOAuthInterceptor;
import lombok.RequiredArgsConstructor;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Enable only after db/更新脚本/v_open_1.0.sql has been applied. */
@Configuration
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
@MapperScan("com.bx.implatform.open.mapper")
@EnableConfigurationProperties(OpenPlatformProperties.class)
@RequiredArgsConstructor
public class OpenPlatformConfig implements WebMvcConfigurer {

    private final OpenOAuthInterceptor openOAuthInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(openOAuthInterceptor)
            .addPathPatterns("/open/v1/**")
            .order(110);
    }
}
