package com.hihops.hops.inquiry.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.service.ImageBindingService;
import com.hihops.hops.inquiry.repository.AttachmentBindingRepository;

/** 메시지 저장과 같은 거래에서만 준비된 첨부를 연결한다. */
@Service
public class AttachmentBindingService {
    /** 분석 실행 하나가 받을 수 있는 이미지 수(ImageRunReferences, AI wire)와 같다. */
    public static final int MAX_IMAGES_PER_INQUIRY = 5;
    private final AttachmentBindingRepository attachments;
    private final ImageBindingService images;
    private final boolean enabled;

    public AttachmentBindingService(AttachmentBindingRepository attachments, ImageBindingService images,
            @Value("${hops.image-attachments.message-link-enabled:false}") boolean enabled) {
        this.attachments = attachments;
        this.images = images;
        this.enabled = enabled;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void validateRevisedContent(UUID messageId, String content) {
        if (!content.isEmpty()) return;
        boolean attached = attachments.hasBound(messageId);
        if (!attached) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "내용 또는 이미지를 첨부해 주세요.");
        }
        if (!enabled) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void bind(UUID ownerId, UUID messageId, @Nullable List<UUID> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) return;
        if (attachmentIds.size() > MAX_IMAGES_PER_INQUIRY || attachmentIds.stream().anyMatch(id -> id == null)
                || attachmentIds.stream().distinct().count() != attachmentIds.size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "첨부 이미지 목록이 올바르지 않습니다.");
        }
        if (!enabled) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);

        // 실행 입력은 문의의 모든 메시지를 담으므로 한도도 문의 단위다. 후속 메시지는 문의 행을 잠근 뒤 호출된다.
        Integer bound = attachments.countBound(messageId);
        if (bound == null || bound + attachmentIds.size() > MAX_IMAGES_PER_INQUIRY) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "한 문의에는 이미지를 최대 5장까지 첨부할 수 있습니다.");
        }

        Map<UUID, Integer> positions = new HashMap<>();
        for (int i = 0; i < attachmentIds.size(); i++) positions.put(attachmentIds.get(i), i);
        List<UUID> orderedIds = new ArrayList<>(attachmentIds);
        orderedIds.sort(UUID::compareTo);
        for (UUID id : orderedIds) {
            images.claim(ownerId, id, ImagePurpose.INQUIRY_ATTACHMENT);
            int updated = attachments.bind(ownerId, messageId, id, positions.get(id));
            if (updated == 0) {
                throw new BusinessException(ErrorCode.INVALID_STATE);
            }
        }
    }
}
