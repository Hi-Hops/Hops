package com.hihops.hops.inquiry.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class InquiryImagePropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void 문의_첨부_보관_기본값은_24시간이다() {
        context.run(result -> assertThat(result.getBean(InquiryImageProperties.class).readyTtl()).isEqualTo(Duration.ofHours(24)));
    }

    @Test
    void 문의_보관_상한을_넘거나_만료를_비활성화할_수_없다() {
        for (String ttl : new String[]{"PT0S", "PT25H", "-PT1S"}) {
            context.withPropertyValues("hops.image-attachments.ready-ttl=" + ttl).run(result -> assertThat(result).hasFailed());
        }
        context.withPropertyValues("hops.image-attachments.ready-ttl=PT1H").run(result -> {
            assertThat(result).hasNotFailed();
            assertThat(result.getBean(InquiryImageProperties.class).readyTtl()).isEqualTo(Duration.ofHours(1));
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(InquiryImageProperties.class)
    static class Config { }
}
