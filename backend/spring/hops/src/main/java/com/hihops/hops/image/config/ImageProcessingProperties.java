package com.hihops.hops.image.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 모든 이미지 용도의 기술적 자원 상한. 기존 설정 접두사를 호환 유지한다. */
@ConfigurationProperties("hops.image-attachments")
public record ImageProcessingProperties(@DefaultValue("2") int processingConcurrency,
        @DefaultValue("PT15S") Duration ocrTimeout) {
    public ImageProcessingProperties {
        if (processingConcurrency < 1 || processingConcurrency > 2
                || ocrTimeout == null || ocrTimeout.toMillis() < 1 || ocrTimeout.compareTo(Duration.ofSeconds(15)) > 0) {
            throw new IllegalArgumentException("이미지 동시 처리·OCR 시간은 허용 범위 안에서 설정해야 합니다");
        }
    }
}
