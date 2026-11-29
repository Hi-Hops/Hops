package com.hihops.hops.image.config;

import java.time.Duration;
import java.util.Base64;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("hops.image-attachments.issuer")
public record ImageStorageIssuerProperties(String bucket, String token,
        @DefaultValue("2m") Duration ttl, @DefaultValue("10s") Duration apiTimeout) {
    public void validate() {
        if (bucket == null || !bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
                || ttl == null || ttl.compareTo(Duration.ofSeconds(10)) < 0 || ttl.compareTo(Duration.ofMinutes(15)) > 0
                || apiTimeout == null || apiTimeout.compareTo(Duration.ofMillis(1)) < 0
                || apiTimeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalStateException("이미지 발급 버킷·TTL·API 시간 제한 설정이 필요합니다");
        }
        try {
            if (token == null || !token.matches("[A-Za-z0-9_-]{43,4096}") || Base64.getUrlDecoder().decode(token).length < 32) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("이미지 발급 토큰은 32바이트 이상 base64url 값이어야 합니다");
        }
    }
}
