package com.hihops.hops.image.domain;

/** 저장 접수, 사용 준비, 사용처 연결, 만료를 나타내는 이미지 원장 상태. */
public enum ImageState {
    PENDING, READY, BOUND, EXPIRED
}
