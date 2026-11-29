package com.hihops.hops.image.service;

import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.repository.ImageLifecycleRepository;
import com.hihops.hops.image.service.port.ImageObjectStore;

import lombok.RequiredArgsConstructor;

/** 정리 대상으로 확정된 첨부의 S3 객체 버전을 한 페이지씩 삭제한다. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageCleanupService {
    private final ImageLifecycleRepository attachments;
    private final ImageObjectStore store;

    public ImageObjectStore.VersionPage deleteVersionPage(UUID id, @Nullable ImageVersionCursor cursor) {
        if (!attachments.eligibleForCleanup(id)) throw new IllegalStateException("첨부가 정리 대상이 아닙니다");
        return store.deleteVersionPage(id, cursor);
    }
}
