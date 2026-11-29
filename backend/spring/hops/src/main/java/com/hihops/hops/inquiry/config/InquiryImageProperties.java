package com.hihops.hops.inquiry.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 문의에 아직 연결하지 않은 첨부의 보관 정책. 다른 이미지 용도에 적용하지 않는다. */
@ConfigurationProperties("hops.image-attachments")
public record InquiryImageProperties(@DefaultValue("PT24H") Duration readyTtl) {
    public InquiryImageProperties {
        if (readyTtl == null || readyTtl.isZero() || readyTtl.isNegative() || readyTtl.compareTo(Duration.ofHours(24)) > 0) {
            throw new IllegalArgumentException("문의 첨부 보관 시간은 0 초과 24시간 이하로 설정해야 합니다");
        }
    }
}
