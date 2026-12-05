package com.hihops.hops.image.domain;

import java.time.Instant;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

/** 메시지·문의·프로필 연결 정보를 갖지 않는 이미지 원장. */
public record ImageAsset(UUID id, UUID ownerId, ImagePurpose purpose, ImageState state, String mediaType,
        int byteSize, Instant createdAt, @Nullable Instant expiresAt) {
}
