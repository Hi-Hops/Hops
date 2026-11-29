package com.hihops.hops.inquiry.service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.service.VerifiedImageReader;
import com.hihops.hops.inquiry.dto.ImageAttachmentRef;
import com.hihops.hops.inquiry.repository.AttachmentHistoryRepository;
import com.hihops.hops.inquiry.repository.AttachmentHistoryRepository.StoredContent;

/** 문의자에게 현재 문의에 결합된 첨부만 투영한다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class AttachmentHistoryReader {
    private final AttachmentHistoryRepository attachments;
    private final VerifiedImageReader images;

    public AttachmentHistoryReader(AttachmentHistoryRepository attachments, VerifiedImageReader images) {
        this.attachments = attachments;
        this.images = images;
    }

    public Map<UUID, List<ImageAttachmentRef>> forMessages(UUID actorId, UUID inquiryId, List<UUID> messageIds) {
        return attachments.forMessages(actorId, inquiryId, messageIds);
    }

    public byte[] content(UUID actorId, UUID inquiryId, UUID attachmentId) {
        StoredContent expected = readable(actorId, inquiryId, attachmentId);
        byte[] bytes = images.read(attachmentId, expected.size(), expected.digest());
        if (!expected.equals(readable(actorId, inquiryId, attachmentId))) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return bytes;
    }

    private StoredContent readable(UUID actorId, UUID inquiryId, UUID attachmentId) {
        return attachments.readable(actorId, inquiryId, attachmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }
}
