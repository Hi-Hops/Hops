package com.hihops.hops.image.dto;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 작업별 응답 필드를 타입으로 구분한다. 서명 URL을 기본 toString에 노출하지 않는다. */
public sealed interface ImageStorageGrant {
    String contractVersion();
    String operation();
    String objectKey();

    record Signed(String contractVersion, String operation, String objectKey, String url,
            String expiresAt, Map<String, String> headers) implements ImageStorageGrant {
        @Override public String toString() { return "ImageStorageGrant.Signed[redacted]"; }
    }

    record Versions(String contractVersion, String operation, String objectKey, List<ObjectVersion> versions,
            @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable ImageVersionCursor nextCursor) implements ImageStorageGrant { }

    record ObjectVersion(String key, String versionId) { }
}
