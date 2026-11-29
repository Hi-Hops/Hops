package com.hihops.hops.inquiry.service;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.repository.StaffImageRepository;
import com.hihops.hops.inquiry.repository.StaffImageRepository.ContentRef;
import com.hihops.hops.inquiry.repository.StaffImageRepository.LinkedRef;
import com.hihops.hops.ticket.service.TicketService;
import com.hihops.hops.ticket.service.TicketService.ImageAccessScope;

import lombok.RequiredArgsConstructor;

/** 현재 티켓 담당 권한과 가림 이미지의 검증된 문제 관계를 함께 확인한다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class StaffImageAccess {
    private final TicketService tickets;
    private final StaffImageRepository images;
    @Transactional(readOnly = true)
    public List<LinkedRef> list(Jwt jwt, UUID ticketId) {
        ImageAccessScope scope = scope(jwt, ticketId);
        return images.list(scope.inquiryId(), scope.problemId());
    }

    @Transactional(readOnly = true)
    public ContentRef readable(Jwt jwt, UUID ticketId, UUID attachmentId) {
        ImageAccessScope scope = scope(jwt, ticketId);
        return images.readable(scope.inquiryId(), scope.problemId(), attachmentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private ImageAccessScope scope(Jwt jwt, UUID ticketId) {
        try {
            return tickets.requireStaffImageScope(jwt, ticketId);
        } catch (BusinessException exception) {
            if (exception.errorCode() == ErrorCode.ACCESS_DENIED) throw new BusinessException(ErrorCode.NOT_FOUND);
            throw exception;
        }
    }

}
