package com.hihops.hops.image.service;

import java.time.Clock;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageState;
import com.hihops.hops.image.dto.ImageMetadata;
import com.hihops.hops.image.repository.ImageAssetRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageAssetQueryService {
    private final ImageAssetRepository images;
    private final Clock clock;

    @Transactional(readOnly = true)
    public ImageMetadata findOwned(UUID ownerId, UUID imageId) {
        var image = images.findOwned(ownerId, imageId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        boolean expired = image.state() == ImageState.READY && image.expiresAt() != null
                && !clock.instant().isBefore(image.expiresAt());
        return new ImageMetadata(image.id(), image.purpose(), expired ? ImageState.EXPIRED : image.state(),
                image.mediaType(), image.byteSize(), image.createdAt(), expired ? null : image.expiresAt());
    }
}
