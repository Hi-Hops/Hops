package com.hihops.hops.image.dto;

import java.util.UUID;

/** 업로드 API 입력. 원문 Base64를 기본 toString에 노출하지 않는다. */
public record ImageUploadCommand(UUID requestId, String mediaType, String dataBase64) {
    @Override public String toString() { return "ImageUploadCommand[redacted]"; }
}
