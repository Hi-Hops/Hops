package com.hihops.hops.image.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** 발급 기능은 저장소 소비 모드와 별도로 켠다. AWS 자격 증명은 발급 서버에서만 사용한다. */
@Configuration
@EnableConfigurationProperties(ImageStorageIssuerProperties.class)
@ConditionalOnProperty(prefix = "hops.image-attachments.issuer", name = "enabled", havingValue = "true")
public class ImageStorageIssuerConfiguration {
    @Bean(destroyMethod = "close")
    AwsCredentialsProvider imageIssuerCredentials(ImageStorageIssuerProperties properties) {
        properties.validate();
        return DefaultCredentialsProvider.builder().build();
    }

    @Bean(destroyMethod = "close")
    S3Presigner imageIssuerPresigner(@Qualifier("imageIssuerCredentials") AwsCredentialsProvider credentials) {
        return S3Presigner.builder().credentialsProvider(credentials)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(false).checksumValidationEnabled(false).build())
                .build();
    }

    @Bean(destroyMethod = "close")
    S3Client imageIssuerS3Client(@Qualifier("imageIssuerCredentials") AwsCredentialsProvider credentials,
            ImageStorageIssuerProperties properties) {
        return S3Client.builder().credentialsProvider(credentials)
                .overrideConfiguration(config -> config.apiCallTimeout(properties.apiTimeout())
                        .apiCallAttemptTimeout(properties.apiTimeout()))
                .build();
    }
}
