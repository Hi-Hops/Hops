package com.hihops.hops.image.service;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.repository.ImageAssetRepository;

import lombok.RequiredArgsConstructor;

/** 사용처의 업무 저장 거래 안에서만 준비된 이미지를 연결 상태로 전환한다. */
@Service
@RequiredArgsConstructor
public class ImageBindingService {
    private final ImageAssetRepository images;

    @Transactional(propagation = Propagation.MANDATORY)
    public void claim(UUID ownerId, UUID imageId, ImagePurpose purpose) {
        if (!images.claim(ownerId, imageId, purpose)) {
            throw new BusinessException(images.owned(ownerId, imageId, purpose)
                    ? ErrorCode.INVALID_STATE : ErrorCode.NOT_FOUND);
        }
    }
}
