package com.hihops.hops.image.domain;

/** URL·서명·토큰·외부 응답 본문과 원인 예외를 보존하지 않는 저장소 오류. */
public final class ImageStorageException extends RuntimeException {
    public ImageStorageException() {
        super("이미지 저장소 요청을 완료할 수 없습니다");
    }
}
