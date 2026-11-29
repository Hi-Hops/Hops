package com.hihops.hops.image.processing;

import java.util.Arrays;
import java.util.Base64;

/** API 입력의 인코딩·PNG 시그니처 검사. 픽셀 검증은 개인정보 보호 파이프라인에서 수행한다. */
public final class PngBase64Decoder {
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
    private PngBase64Decoder() { }

    public static byte[] decode(String mediaType, String encoded) {
        if (!"image/png".equals(mediaType) || encoded == null || encoded.length() > 6990508) {
            throw new IllegalArgumentException("지원하지 않는 이미지 입력입니다");
        }
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length < PNG_SIGNATURE.length || !Arrays.equals(PNG_SIGNATURE, Arrays.copyOf(bytes, PNG_SIGNATURE.length))) {
            throw new IllegalArgumentException("PNG 형식이 아닙니다");
        }
        return bytes;
    }
}
