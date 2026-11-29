package com.hihops.hops.image.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.hihops.hops.image.service.port.ImageObjectStore;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import tools.jackson.databind.json.JsonMapper;

class ImageStorageIssuerConfigurationTest {
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(ImageStorageIssuerConfiguration.class, ImageStorageConfiguration.class)
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    @Test
    void 기본비활성에서는_발급용_SDK나_자격증명을_만들지_않는다() {
        context.run(result -> assertThat(result).hasNotFailed().doesNotHaveBean(AwsCredentialsProvider.class)
                .doesNotHaveBean(S3Presigner.class));
    }

    @Test
    void SDK저장모드와_발급기능을_같이_켜도_클라이언트가_혼동되지_않는다() {
        context.withSystemProperties("aws.region=ap-northeast-2")
                .withPropertyValues("hops.image-attachments.enabled=true", "hops.image-attachments.bucket=fixture-private-bucket",
                        "hops.image-attachments.issuer.enabled=true", "hops.image-attachments.issuer.bucket=fixture-private-bucket",
                        "hops.image-attachments.issuer.token=" + TOKEN)
                .run(result -> {
                    assertThat(result).hasNotFailed().hasSingleBean(ImageObjectStore.class).hasSingleBean(S3Presigner.class);
                    assertThat(result.getBeansOfType(S3Client.class)).hasSize(2);
                });
    }

    @Test
    void 버킷_토큰_시간설정이_유효하지_않으면_시작하지_않는다() {
        context.withPropertyValues("hops.image-attachments.issuer.enabled=true")
                .run(result -> assertThat(result).hasFailed());
        for (var properties : List.of(
                new ImageStorageIssuerProperties("fixture-private-bucket", "short", Duration.ofMinutes(2), Duration.ofSeconds(10)),
                new ImageStorageIssuerProperties("fixture-private-bucket", TOKEN, Duration.ofSeconds(9), Duration.ofSeconds(10)),
                new ImageStorageIssuerProperties("fixture-private-bucket", TOKEN, Duration.ofMinutes(16), Duration.ofSeconds(10)))) {
            assertThatThrownBy(properties::validate).isInstanceOf(IllegalStateException.class);
        }
    }
}
