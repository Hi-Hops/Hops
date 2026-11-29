package com.hihops.hops.global.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import com.hihops.hops.image.config.ImageStorageIssuerProperties;

/** AI 내부 토큰과 사용자 JWT를 이미지 저장소의 발급 권한으로 재사용하지 않는다. */
@Configuration
@EnableConfigurationProperties(ImageStorageIssuerProperties.class)
@ConditionalOnProperty(prefix = "hops.image-attachments.issuer", name = "enabled", havingValue = "true")
public class ImageStorageIssuerSecurityConfig {
    @Bean
    @Order(0)
    SecurityFilterChain imageStorageIssuerChain(HttpSecurity http, SecurityErrorResponder errors,
            ImageStorageIssuerProperties properties,
            @Value("${SPRING_SERVICE_TOKEN:}") String aiToSpringToken,
            @Value("${AI_SERVICE_TOKEN:}") String springToAiToken) throws Exception {
        properties.validate();
        if (properties.token().equals(aiToSpringToken) || properties.token().equals(springToAiToken)) {
            throw new IllegalStateException("이미지 발급 토큰은 AI 서비스 토큰과 분리해야 합니다");
        }
        http.securityMatcher("/internal/v2/image-storage/**")
                .csrf(AbstractHttpConfigurer::disable).cors(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable).formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().authenticated())
                .exceptionHandling(e -> e.authenticationEntryPoint(errors).accessDeniedHandler(errors))
                .addFilterBefore(new InternalServiceSecurityConfig.ServiceBearerFilter(properties.token(), errors,
                        "hops-image-storage"), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
