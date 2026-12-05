package com.hihops.hops.image.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.image.repository.ImageLifecycleRepository;

import lombok.RequiredArgsConstructor;

/** 만료된 미결합 첨부를 정리 대상으로 확정한다. 객체 삭제는 수행하지 않는다. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageExpiryService {

    private final ImageLifecycleRepository attachments;

    @Transactional
    public int expireBatch() {
        return attachments.expireUnboundBatch();
    }
}
