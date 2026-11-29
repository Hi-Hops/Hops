package com.hihops.hops.inquiry.service;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.service.VerifiedImageReader;
import com.hihops.hops.inquiry.dto.ImageAttachmentRef;

import lombok.RequiredArgsConstructor;

/** 저장소 호출은 권한 확인 거래 밖에서 수행하고 반환 전에 현재 권한을 다시 검사한다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class StaffImageContentService {
    private final StaffImageAccess access;
    private final VerifiedImageReader images;

    public List<ImageAttachmentRef> list(Jwt jwt, UUID ticketId) {
        var before = access.list(jwt, ticketId);
        if (!before.equals(access.list(jwt, ticketId))) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        return before.stream().map(item -> new ImageAttachmentRef(item.id(), "image/png", item.byteSize())).toList();
    }

    public byte[] content(Jwt jwt, UUID ticketId, UUID attachmentId) {
        var before = access.readable(jwt, ticketId, attachmentId);
        byte[] bytes = images.read(attachmentId, before.size(), before.digest());
        if (!before.equals(access.readable(jwt, ticketId, attachmentId))) throw new BusinessException(ErrorCode.NOT_FOUND);
        return bytes;
    }

}
