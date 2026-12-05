package com.hihops.hops.image.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.hihops.hops.image.client.ocr.Tess4jOcrEngine;
import com.hihops.hops.image.client.ocr.Tess4jNativeOcr;
import com.hihops.hops.image.client.ocr.TessdataResources;
import com.hihops.hops.image.service.port.OcrEngine;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;

class OcrIntegrationConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void 이미지_활성화시_보호_정책에_OCR_연동_구현을_인터페이스로_주입한다() {
        context.withPropertyValues("hops.image-attachments.enabled=true").run(result -> {
            assertThat(result).hasNotFailed().hasSingleBean(OcrEngine.class).hasSingleBean(ImagePrivacyProtector.class);
            assertThat(result.getBean(OcrEngine.class)).isInstanceOf(Tess4jOcrEngine.class);
        });
        assertThat(Arrays.stream(ImagePrivacyProtector.class.getDeclaredFields()).map(field -> field.getType().getName()))
                .contains(OcrEngine.class.getName())
                .noneMatch(type -> type.startsWith("com.hihops.hops.image.client"));
    }

    @Test
    void 이미지_기능이_꺼져있으면_OCR_연동과_보호_파이프라인을_생성하지_않는다() {
        context.run(result -> assertThat(result).hasNotFailed().doesNotHaveBean(OcrEngine.class)
                .doesNotHaveBean(ImagePrivacyProtector.class));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ImageProcessingProperties.class)
    @Import({Tess4jOcrEngine.class, Tess4jNativeOcr.class, TessdataResources.class, ImagePrivacyProtector.class})
    static class Config { }
}
