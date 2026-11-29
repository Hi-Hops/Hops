package com.hihops.hops.image.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.service.port.ImageObjectStore;

/** 저장소 바이트의 크기와 digest만 검증한다. 현재 접근 권한은 호출 서비스가 검사한다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class VerifiedImageReader {
    private final ImageObjectStore store;

    public VerifiedImageReader(ImageObjectStore store) { this.store = store; }

    public byte[] read(UUID id, int size, String digest) {
        try {
            byte[] bytes = store.get(id);
            if (bytes.length != size || !sha256(bytes).equals(digest)) throw new ImageStorageException();
            return bytes;
        } catch (ImageStorageException failure) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", unavailable);
        }
    }
}
