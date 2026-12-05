package com.hihops.hops.image.domain;

import java.util.Objects;

/** 적용한 용도·정책 버전과 처리된 바이트. 업무 저장·공개 승인을 뜻하지 않는다. */
public record ProcessedImage(ImagePurpose purpose, String policyVersion, byte[] content) {
    public ProcessedImage {
        Objects.requireNonNull(purpose);
        Objects.requireNonNull(policyVersion);
        content = Objects.requireNonNull(content).clone();
    }

    @Override public byte[] content() { return content.clone(); }
    @Override public String toString() { return "ProcessedImage[purpose=" + purpose + ", policyVersion=" + policyVersion + "]"; }
}
