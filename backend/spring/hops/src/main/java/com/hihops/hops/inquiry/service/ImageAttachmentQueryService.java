package com.hihops.hops.inquiry.service;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.inquiry.dto.ImageAttachmentMetadata;
import com.hihops.hops.inquiry.repository.ImageAttachmentQueryRepository;

import lombok.RequiredArgsConstructor;

/** 문의자 메타데이터 조회 유스케이스. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageAttachmentQueryService {
    private final ImageAttachmentQueryRepository attachments;
    public ImageAttachmentMetadata findOwned(UUID ownerId, UUID attachmentId) {
        return attachments.findOwned(ownerId, attachmentId);
    }
}
