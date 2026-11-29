package com.hihops.hops.image.dto;

import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageLimits;

/** 발급 API는 저장소·URL·TTL을 입력받지 않고 정해진 첨부 key와 작업만 받는다. */
public record ImageStorageGrantCommand(String contractVersion, Operation operation, String objectKey,
        String contentType, Long contentLength, String contentSha256, String checksumSha256,
        String ifNoneMatch, ImageVersionCursor cursor, String versionId) {
    public enum Operation { PUT, GET, LIST_VERSIONS, DELETE_VERSION }

    public UUID validate() {
        if (!ImageStorageContract.VERSION.equals(contractVersion) || operation == null || objectKey == null
                || !objectKey.matches("chat-attachments/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw invalid();
        }
        boolean uploadFields = contentType != null || contentLength != null || contentSha256 != null
                || checksumSha256 != null || ifNoneMatch != null;
        if (operation != Operation.PUT && uploadFields) throw invalid();
        if (operation != Operation.LIST_VERSIONS && cursor != null) throw invalid();
        if (operation != Operation.DELETE_VERSION && versionId != null) throw invalid();
        switch (operation) {
            case PUT -> {
                if (!"image/png".equals(contentType) || contentLength == null || contentLength < 1
                        || contentLength > ImageLimits.MAX_OUTPUT_BYTES || !"*".equals(ifNoneMatch)
                        || contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}") || checksumSha256 == null) {
                    throw invalid();
                }
                String expected = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(contentSha256));
                if (!expected.equals(checksumSha256)) throw invalid();
            }
            case LIST_VERSIONS -> {
                if (cursor != null && (cursor.keyMarker() == null || !cursor.keyMarker().startsWith(objectKey)
                        || cursor.keyMarker().length() > 1024 || !safeVersion(cursor.versionIdMarker()))) throw invalid();
            }
            case DELETE_VERSION -> { if (!safeVersion(versionId)) throw invalid(); }
            case GET -> { }
        }
        return UUID.fromString(objectKey.substring("chat-attachments/".length()));
    }

    private static boolean safeVersion(String value) {
        return value != null && !value.isBlank() && value.length() <= 1024
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static BusinessException invalid() { return new BusinessException(ErrorCode.INVALID_INPUT); }
}
