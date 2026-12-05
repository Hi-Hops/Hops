package com.hihops.hops.inquiry.privacy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.service.port.ImageProcessingPolicy;

import lombok.RequiredArgsConstructor;

/** 문의 첨부는 현재 OCR 개인정보 가림을 필수로 수행한다. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class InquiryImageProcessingPolicy implements ImageProcessingPolicy {
    private final ImagePrivacyProtector protector;
    @Override public ImagePurpose purpose() { return ImagePurpose.INQUIRY_ATTACHMENT; }
    @Override public String version() { return ImagePrivacyProtector.VERSION; }
    @Override public byte[] process(byte[] input) { return protector.protect(input); }
}
