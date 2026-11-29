package com.hihops.hops.image.domain;

/** 안전한 실패 분류만 보존한다. 원본·OCR 텍스트·프로세스 오류는 보존하지 않는다. */
public final class ImageProcessingException extends RuntimeException {
    public enum Reason { BUSY, TIMEOUT, INTERRUPTED, OCR_FAILED, INVALID_OCR_OUTPUT, POLICY_UNAVAILABLE, INVALID_POLICY_OUTPUT }
    private final Reason reason;

    public ImageProcessingException(Reason reason) {
        super("이미지 처리를 완료하지 못했습니다");
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
