package com.hihops.hops.image.domain;

/** 정책이 완화할 수 없는 공통 이미지 자원 상한. 용도별 정책은 이보다 좁게 제한할 수 있다. */
public final class ImageLimits {
    public static final int MAX_INPUT_BYTES = 5 * 1024 * 1024;
    public static final int MAX_OUTPUT_BYTES = 8 * 1024 * 1024;
    public static final int MAX_DIMENSION = 8192;
    public static final long MAX_PIXELS = 16_000_000L;
    private ImageLimits() { }
}
