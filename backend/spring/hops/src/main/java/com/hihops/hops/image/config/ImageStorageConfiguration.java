package com.hihops.hops.image.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.hihops.hops.image.client.storage.PresignedImageStore;
import com.hihops.hops.image.client.storage.S3ImageObjectStore;
import com.hihops.hops.image.service.port.ImageObjectStore;

import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableConfigurationProperties({PresignedStorageProperties.class, ImageProcessingProperties.class})
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageStorageConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "hops.image-attachments", name = "storage-mode", havingValue = "sdk", matchIfMissing = true)
    S3Client attachmentS3Client() {
        return S3Client.create();
    }

    @Bean
    ImageObjectStore imageObjectStore(@Qualifier("attachmentS3Client") ObjectProvider<S3Client> attachmentS3Client, JsonMapper mapper,
            PresignedStorageProperties presigned,
            @Value("${hops.image-attachments.storage-mode:sdk}") String mode,
            @Value("${hops.image-attachments.bucket:}") String bucket) {
        return switch (mode) {
            case "sdk" -> new S3ImageObjectStore(attachmentS3Client.getObject(), bucket);
            case "presigned" -> new PresignedImageStore(presigned, mapper);
            default -> throw new IllegalArgumentException("이미지 저장 방식은 sdk 또는 presigned 이어야 합니다");
        };
    }
}
