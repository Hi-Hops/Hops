package com.hihops.hops.image.processing;

import java.io.IOException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.service.port.ImageProcessingPolicy;

/** 프로필은 형식·크기 검증과 메타데이터 제거를 수행하며 문의용 OCR 가림을 적용하지 않는다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ProfileImageProcessingPolicy implements ImageProcessingPolicy {
    public static final String VERSION = "profile-normalized-v1";
    @Override public ImagePurpose purpose() { return ImagePurpose.PROFILE; }
    @Override public String version() { return VERSION; }

    @Override public byte[] process(byte[] input) {
        try { return ImageNormalizer.sanitize(input); }
        catch (IOException invalid) { throw new IllegalArgumentException("프로필 이미지를 처리할 수 없습니다"); }
    }
}
