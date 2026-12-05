package com.hihops.hops.agent.service;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.agent.internal.InternalImageAccess;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.service.VerifiedImageReader;

/** 실행 권한은 저장소 호출 전후 별도 거래에서 확인한다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class InternalImageContentService {
    private final InternalImageAccess access;
    private final VerifiedImageReader images;

    public InternalImageContentService(InternalImageAccess access, VerifiedImageReader images) {
        this.access = access;
        this.images = images;
    }

    public byte[] content(UUID runId, int inquiryVersion, UUID attachmentId) {
        if (inquiryVersion < 1) throw new BusinessException(ErrorCode.INVALID_INPUT);
        var expected = access.requireReadable(runId, inquiryVersion, attachmentId);
        byte[] bytes = images.read(attachmentId, expected.size(), expected.digest());
        if (!expected.equals(access.requireReadable(runId, inquiryVersion, attachmentId))) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return bytes;
    }
}
