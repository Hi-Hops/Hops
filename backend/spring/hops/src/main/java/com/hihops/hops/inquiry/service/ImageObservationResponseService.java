package com.hihops.hops.inquiry.service;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.global.idempotency.CommandResult;
import com.hihops.hops.global.idempotency.IdempotencyService;
import com.hihops.hops.global.idempotency.IdempotentRequest;
import com.hihops.hops.global.idempotency.ResourceRef;
import com.hihops.hops.global.idempotency.ResourceType;
import com.hihops.hops.inquiry.domain.Inquiry;
import com.hihops.hops.inquiry.domain.InquiryStatus;
import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.dto.ImageObservationResponseCommand;
import com.hihops.hops.inquiry.repository.ImageObservationRepository.ResponseUpdate;
import com.hihops.hops.inquiry.repository.ImageObservationRepository.Row;
import com.hihops.hops.inquiry.repository.ImageObservationRepository;
import com.hihops.hops.inquiry.repository.InquiryRepository;
import com.hihops.hops.inquiry.repository.MessageRepository;
import com.hihops.hops.realtime.dto.MessageStoredEvent;

import lombok.RequiredArgsConstructor;

/** 문의자 확인은 관찰 사실에 대한 응답이다. 티켓·해결 상태를 변경하지 않는다. */
@Service
@RequiredArgsConstructor
public class ImageObservationResponseService {
    private final InquiryRepository inquiries;
    private final IdempotencyService idempotency;
    private final ImageObservationRepository observationRepository;
    private final ApplicationEventPublisher events;
    private final MessageRepository messages;
    private final GuideVisibility guides;
    private final InquiryAnalysisCoordinator analysis;

    public CommandResult respond(IdempotentRequest request, UUID inquiryId, ImageObservationResponseCommand command) {
        List<UUID> ids = command.responses().stream().map(ImageObservationResponseCommand.Response::observationId).toList();
        if (new HashSet<>(ids).size() != ids.size()) throw new BusinessException(ErrorCode.INVALID_INPUT);
        // 같은 키의 재조회에도 현재 문의 소유권을 먼저 확인한다.
        inquiries.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return idempotency.execute(request, operationId -> {
            apply(request.actorId(), inquiryId, operationId, command, ids);
            return new ResourceRef(ResourceType.INQUIRY, inquiryId);
        });
    }

    private void apply(UUID actorId, UUID inquiryId, UUID operationId, ImageObservationResponseCommand command,
            List<UUID> ids) {
        Inquiry inquiry = inquiries.findByIdAndDeletedAtIsNull(inquiryId)
                .filter(found -> found.getRequester().getId().equals(actorId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (inquiry.getVersion() != command.expectedInquiryVersion()) {
            throw new BusinessException(ErrorCode.INQUIRY_VERSION_CONFLICT);
        }
        if (inquiry.getInquiryStatus() == InquiryStatus.CLOSED || inquiry.getInquiryStatus() == InquiryStatus.RESOLVED) {
            throw new BusinessException(ErrorCode.INVALID_STATE);
        }
        // 문의자에게 현재 보여줄 수 있는 질문만 잠근다. 오래된 이미지·메시지와 미공개 관찰은 존재를 숨긴다.
        Map<UUID, Row> rows = observationRepository.lockVisible(actorId, inquiryId, ids);
        if (rows.size() != ids.size()) throw new BusinessException(ErrorCode.NOT_FOUND);
        Set<UUID> answerIds = rows.values().stream().map(Row::answerId).collect(Collectors.toSet());
        var answerMessages = messages.findAllById(answerIds);
        if (answerMessages.size() != answerIds.size()
                || guides.viewsOf(inquiry, answerMessages).values().stream().anyMatch(GuideVisibility.GuideView::hidden)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        for (var response : command.responses()) {
            if (rows.get(response.observationId()).revision() != response.expectedObservationRevision()) {
                throw new BusinessException(ErrorCode.OBSERVATION_VERSION_CONFLICT);
            }
        }
        List<ResponseUpdate> updates = command.responses().stream().map(response -> new ResponseUpdate(
                response.observationId(), response.expectedObservationRevision(), response.decision().name())).toList();
        int[] changed = observationRepository.updateResponses(updates);
        for (int count : changed) if (count != 1) throw new BusinessException(ErrorCode.OBSERVATION_VERSION_CONFLICT);
        observationRepository.appendResponses(updates, operationId, actorId);
        inquiry.recordInput();
        var trigger = messages.findAllById(rows.values().stream().map(Row::sourceId).distinct().toList()).stream()
                .max(Comparator.comparingInt(Message::getSequenceNo)).orElseThrow();
        analysis.resumeAfterImageResponse(inquiry, trigger,
                rows.values().stream().map(Row::problemId).distinct().toList(), command.requestId());
        answerIds.forEach(answerId -> events.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), answerId, null)));
    }

}
