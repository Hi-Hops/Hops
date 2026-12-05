package com.hihops.hops.inquiry.service;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.ImageAttachmentSource;
import com.hihops.hops.inquiry.repository.ImageProblemLinkRepository;

import lombok.RequiredArgsConstructor;

/** 문의 행 잠금과 같은 거래 안에서 이미지 공개 관계와 이력을 변경한다. */
@Component
@RequiredArgsConstructor
public class ImageProblemLinks {
    private final ImageProblemLinkRepository links;
    private final ApplicationEventPublisher events;

    public ImageAttachmentSource requireOwned(UUID actorId, UUID inquiryId, UUID attachmentId, boolean lock) {
        return links.findOwned(actorId, inquiryId, attachmentId, lock)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void replace(UUID actorId, UUID inquiryId, UUID attachmentId, UUID operationId, ImageAttachmentSource source,
            int expectedRevision, List<UUID> problemIds) {
        if (problemIds.size() > 100 || problemIds.stream().anyMatch(Objects::isNull)
                || new HashSet<>(problemIds).size() != problemIds.size()) throw new BusinessException(ErrorCode.INVALID_INPUT);
        if (source.linkRevision() != expectedRevision) throw new BusinessException(ErrorCode.ATTACHMENT_LINK_VERSION_CONFLICT);
        if (!problemIds.isEmpty()) {
            if (!links.guarded(attachmentId)) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이미지 보호 처리가 완료되지 않았습니다. 다시 첨부해 주세요.");
            }
            if (!new HashSet<>(links.knownProblems(inquiryId, problemIds)).equals(new HashSet<>(problemIds))) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
        }
        Set<UUID> changedProblems = new HashSet<>(problemIds);
        changedProblems.addAll(links.linkedProblems(attachmentId));
        int next = Math.incrementExact(source.linkRevision());
        links.history(attachmentId, next, actorId, operationId, source.messageRevision(), "USER_CONFIRMED", problemIds);
        if (links.replace(attachmentId, next, source.messageRevision(), source.linkRevision(), problemIds) != 1) {
            throw new BusinessException(ErrorCode.ATTACHMENT_LINK_VERSION_CONFLICT);
        }
        notifyTickets(inquiryId, changedProblems);
    }

    /** 정정 거래에서 이전 공개 관계와 이력을 함께 변경한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void invalidateForRevision(UUID actorId, UUID inquiryId, UUID messageId, int newMessageRevision, UUID operationId) {
        var rows = links.lockRevisable(actorId, messageId);
        if (rows.isEmpty()) return;
        var changedProblems = links.linkedProblems(rows.stream().map(ImageProblemLinkRepository.LinkVersion::attachmentId).toList());
        links.invalidate(rows, actorId, operationId, newMessageRevision);
        notifyTickets(inquiryId, changedProblems);
    }

    private void notifyTickets(UUID inquiryId, Collection<UUID> problemIds) {
        if (!problemIds.isEmpty()) links.notifications(inquiryId, problemIds).forEach(events::publishEvent);
    }
}
