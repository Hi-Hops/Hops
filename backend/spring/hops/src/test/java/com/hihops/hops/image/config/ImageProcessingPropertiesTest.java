package com.hihops.hops.image.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ImageProcessingPropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void 기존_동시실행과_OCR_시간_기본값을_유지한다() {
        context.run(result -> {
            assertThat(result).hasNotFailed();
            var properties = result.getBean(ImageProcessingProperties.class);
            assertThat(properties.processingConcurrency()).isEqualTo(2);
            assertThat(properties.ocrTimeout()).isEqualTo(Duration.ofSeconds(15));
        });
    }

    @Test
    void 설정으로_기존_자원_상한을_늘리거나_제한을_없애지_못한다() {
        for (String invalid : new String[]{"processing-concurrency=3", "processing-concurrency=0",
                "ocr-timeout=PT16S", "ocr-timeout=PT0S"}) {
            context.withPropertyValues("hops.image-attachments." + invalid).run(result -> assertThat(result).hasFailed());
        }
    }

    @Test
    void 환경별로_더_낮은_상한을_설정할_수_있다() {
        context.withPropertyValues("hops.image-attachments.processing-concurrency=1",
                "hops.image-attachments.ocr-timeout=PT5S").run(result -> {
                    assertThat(result).hasNotFailed();
                    assertThat(result.getBean(ImageProcessingProperties.class).processingConcurrency()).isEqualTo(1);
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ImageProcessingProperties.class)
    static class Config { }
}
