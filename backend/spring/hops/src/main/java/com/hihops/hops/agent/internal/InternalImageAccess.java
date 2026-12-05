package com.hihops.hops.agent.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.agent.dto.AiRunRequest.ImageRef;
import com.hihops.hops.agent.dto.AiRunRequest.InputMessage;
import com.hihops.hops.agent.repository.RunImageRepository;
import com.hihops.hops.agent.repository.RunImageRepository.ContentRef;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.SenderType;

/** 현재 실행과 고정된 참조의 접근을 확인한다. 외부 저장소 호출 전에 거래를 끝낸다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class InternalImageAccess {
    private final InternalRunAccess runAccess;
    private final RunImageRepository images;

    InternalImageAccess(InternalRunAccess runAccess, RunImageRepository images) {
        this.runAccess = runAccess;
        this.images = images;
    }

    @Transactional(readOnly = true)
    public ContentRef requireReadable(UUID runId, int inquiryVersion, UUID attachmentId) {
        var access = runAccess.active(runId, inquiryVersion);
        List<ReferencedMessage> matches = new ArrayList<>();
        for (InputMessage message : access.input().messages()) {
            if (message.imageAttachments() == null) continue;
            for (ImageRef image : message.imageAttachments()) {
                if (attachmentId.equals(image.attachmentId())) matches.add(new ReferencedMessage(message, image));
            }
        }
        if (matches.size() != 1 || matches.getFirst().message().sender() != SenderType.USER) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        ReferencedMessage source = matches.getFirst();
        String digest = source.image().digest();
        if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new BusinessException(ErrorCode.INVALID_STATE);
        return images.readable(attachmentId, access.inquiry().getRequester().getId(), source.message().id(),
                access.inquiry().getId(), source.message().revision(), digest)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private record ReferencedMessage(InputMessage message, ImageRef image) { }
}
