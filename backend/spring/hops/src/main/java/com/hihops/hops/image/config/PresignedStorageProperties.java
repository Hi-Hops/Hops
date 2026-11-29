package com.hihops.hops.image.config;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 발급 API 인증 정보와 허용된 객체 저장소 origin은 서버에서만 설정한다. */
@ConfigurationProperties("hops.image-attachments.presigned")
public record PresignedStorageProperties(URI issuerUrl, String token,
        @DefaultValue Set<URI> allowedOrigins,
        @DefaultValue("false") boolean allowLocalHttp,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("15s") Duration requestTimeout) { }
