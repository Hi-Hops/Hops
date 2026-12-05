package com.hihops.hops.image.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.hihops.hops.image.client.storage.PresignedImageStore;
import com.hihops.hops.image.client.storage.S3ImageObjectStore;
import com.hihops.hops.image.service.port.ImageObjectStore;

import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

class ImageStorageConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(ImageStorageConfiguration.class)
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    @Test
    void 기존_sdk_모드도_같은_인터페이스로_구성된다() {
        context.withSystemProperties("aws.region=ap-northeast-2")
                .withPropertyValues("hops.image-attachments.enabled=true", "hops.image-attachments.bucket=fixture-private-bucket")
                .run(result -> {
                    assertThat(result).hasNotFailed().hasSingleBean(ImageObjectStore.class).hasSingleBean(S3Client.class);
                    assertThat(result.getBean(ImageObjectStore.class)).isInstanceOf(S3ImageObjectStore.class);
                });
    }

    @Test
    void presigned_모드는_AWS_자격증명과_SDK클라이언트_없이_구성된다() {
        context.withPropertyValues("hops.image-attachments.enabled=true", "hops.image-attachments.storage-mode=presigned",
                "hops.image-attachments.presigned.issuer-url=https://issuer.example.test/sign",
                "hops.image-attachments.presigned.token=fixture-token",
                "hops.image-attachments.presigned.allowed-origins=https://bucket.s3.ap-northeast-2.amazonaws.com")
                .run(result -> {
                    assertThat(result).hasNotFailed().hasSingleBean(ImageObjectStore.class).doesNotHaveBean(S3Client.class);
                    assertThat(result.getBean(ImageObjectStore.class)).isInstanceOf(PresignedImageStore.class);
                });
    }

    @Test
    void 미설정_발급API와_알수없는_모드는_SDK로_대체하지_않는다() {
        context.withPropertyValues("hops.image-attachments.enabled=true", "hops.image-attachments.storage-mode=presigned")
                .run(result -> assertThat(result).hasFailed());
        context.withPropertyValues("hops.image-attachments.enabled=true", "hops.image-attachments.storage-mode=unknown")
                .run(result -> assertThat(result).hasFailed());
    }

    @Test
    void 기본_비활성에서는_저장소를_만들지_않는다() {
        context.run(result -> assertThat(result).hasNotFailed().doesNotHaveBean(ImageObjectStore.class)
                .doesNotHaveBean(S3Client.class));
    }
}
