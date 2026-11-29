package com.hihops.hops.image.dto;

import java.time.Instant;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.domain.ImageState;

/** 소유자 조회용 이미지 메타데이터. 저장소 주소나 업무 연결 정보를 노출하지 않는다. */
public record ImageMetadata(UUID id, ImagePurpose purpose, ImageState state, String mediaType, int byteSize,
        Instant createdAt, @Nullable Instant expiresAt) {
}
