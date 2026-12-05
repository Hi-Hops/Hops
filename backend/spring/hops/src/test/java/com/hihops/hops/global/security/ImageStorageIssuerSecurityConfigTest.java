package com.hihops.hops.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;

import tools.jackson.databind.json.JsonMapper;

class ImageStorageIssuerSecurityConfigTest {
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private final WebApplicationContextRunner context = new WebApplicationContextRunner()
            .withUserConfiguration(ImageStorageIssuerSecurityConfig.class, WebSecurity.class)
            .withPropertyValues("hops.image-attachments.issuer.enabled=true", "hops.image-attachments.issuer.bucket=fixture-private-bucket",
                    "hops.image-attachments.issuer.token=" + TOKEN);

    @Test
    void AI_양방향_토큰과_같은_값을_발급_토큰으로_사용할_수_없다() {
        context.withPropertyValues("SPRING_SERVICE_TOKEN=" + TOKEN).run(result -> assertThat(result).hasFailed());
        context.withPropertyValues("AI_SERVICE_TOKEN=" + TOKEN).run(result -> assertThat(result).hasFailed());
    }

    @Test
    void 분리한_전용토큰은_독립된_security_chain으로_구성된다() {
        context.run(result -> assertThat(result).hasNotFailed().hasBean("imageStorageIssuerChain"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    static class WebSecurity {
        @Bean JsonMapper mapper() { return JsonMapper.builder().build(); }
        @Bean SecurityErrorResponder errors(JsonMapper mapper) { return new SecurityErrorResponder(mapper); }
    }
}
