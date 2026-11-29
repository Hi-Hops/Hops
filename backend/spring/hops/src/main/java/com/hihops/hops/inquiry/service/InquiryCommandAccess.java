package com.hihops.hops.inquiry.service;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.Inquiry;
import com.hihops.hops.inquiry.domain.InquiryProblem;
import com.hihops.hops.inquiry.domain.InquiryStatus;
import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.domain.MessageStatus;
import com.hihops.hops.inquiry.domain.ProblemStateView;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.inquiry.repository.InquiryProblemRepository;
import com.hihops.hops.inquiry.repository.InquiryRepository;
import com.hihops.hops.inquiry.repository.MessageRepository;
import com.hihops.hops.ticket.domain.Ticket;
import com.hihops.hops.ticket.repository.TicketRepository;

import lombok.RequiredArgsConstructor;

/** 변경 명령이 같은 거래에서 사용할 현재 문의·메시지·문제 범위를 읽는다. */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class InquiryCommandAccess {
    private final InquiryRepository inquiryRepository;
    private final InquiryProblemRepository inquiryProblemRepository;
    private final MessageRepository messageRepository;
    private final TicketRepository ticketRepository;

    public Message userMessage(UUID inquiryId, UUID messageId) {
        return messageRepository.findById(messageId)
                .filter(found -> found.getInquiry().getId().equals(inquiryId) && !found.isDeleted()
                        && found.getSenderType() == SenderType.USER && found.getMessageStatus() == MessageStatus.COMPLETED)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    /**
     * 이 문의에서 보완할 수 있는 문제와, 그중 티켓이 배정된 문제.
     * 해결됐거나(RESOLVED) 지원 범위 밖(OUT_OF_SCOPE)인 문제는 대상이 될 수 없다. 완료한 티켓·문제를 다시 열지 않는다
     * (TARGET_CONTRACT 4절 "완료 티켓의 이후 같은 현상은 새 문의 진입을 안내하고 재오픈하지 않는다"). 브라우저가 선택지에서 빼더라도 서버가 막는다.
     */
    public record ProblemScope(Set<UUID> linkable, Set<UUID> assigned) {
    }

    public ProblemScope scopeOf(UUID inquiryId) {
        Set<UUID> linkable = new HashSet<>();
        Set<UUID> assigned = new HashSet<>();
        for (InquiryProblem problem : inquiryProblemRepository.findByInquiry_IdAndDeletedAtIsNullOrderByProblemNo(inquiryId)) {
            Optional<Ticket> ticket = ticketRepository.findByInquiryProblem_Id(problem.getId()).filter(t -> !t.isDeleted());
            String state = ProblemStateView.of(problem, ticket, false);
            if ("RESOLVED".equals(state) || "OUT_OF_SCOPE".equals(state)) {
                continue;
            }
            linkable.add(problem.getId());
            if (ticket.isPresent()) {
                assigned.add(problem.getId());
            }
        }
        return new ProblemScope(linkable, assigned);
    }

    // 문의 행을 잠그고, 화면이 본 버전이며 아직 끝나지 않은 문의인지 확인한다
    public Inquiry lockOpenInquiry(UUID requesterId, UUID inquiryId, int expectedInquiryVersion) {
        Inquiry inquiry = inquiryRepository.findByIdAndDeletedAtIsNull(inquiryId)
                .filter(found -> found.getRequester().getId().equals(requesterId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (inquiry.getVersion() != expectedInquiryVersion) {
            throw new BusinessException(ErrorCode.INQUIRY_VERSION_CONFLICT);
        }
        if (isClosed(inquiry)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "종료된 문의입니다. 같은 현상은 새 문의로 접수해 주세요.");
        }
        return inquiry;
    }

    private static boolean isClosed(Inquiry inquiry) {
        return inquiry.getInquiryStatus() == InquiryStatus.RESOLVED || inquiry.getInquiryStatus() == InquiryStatus.CLOSED;
    }
}
