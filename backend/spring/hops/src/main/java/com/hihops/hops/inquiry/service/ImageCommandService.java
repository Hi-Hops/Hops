package com.hihops.hops.inquiry.service;

import java.util.UUID;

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
import com.hihops.hops.inquiry.dto.ImageAnalysisRunCommand;
import com.hihops.hops.inquiry.dto.ImageAnalysisTargetCommand;
import com.hihops.hops.inquiry.dto.ImageProblemLinkCommand;
import com.hihops.hops.inquiry.repository.InquiryRepository;
import com.hihops.hops.realtime.dto.MessageStoredEvent;

import lombok.RequiredArgsConstructor;

/** 이미지 공개·분석 대상·재분석 명령을 멱등성 거래 안에서 처리한다. */
@Service
@RequiredArgsConstructor
public class ImageCommandService {
    private final IdempotencyService idempotencyService;
    private final InquiryRepository inquiryRepository;
    private final ImageProblemLinks imageProblemLinks;
    private final ImageAnalysisTargets imageAnalysisTargets;
    private final InquiryCommandAccess commandAccess;
    private final InquiryAnalysisCoordinator analysis;
    private final ApplicationEventPublisher eventPublisher;

    /** 이미지 전체의 공개 대상을 교체한다. 이력 응답에는 이미지 내용이 들어가지 않는다. */
    public CommandResult linkImageProblems(IdempotentRequest request, UUID inquiryId, UUID attachmentId,
            ImageProblemLinkCommand command) {
        if (command.problemIds().stream().distinct().count() != command.problemIds().size()
                || (!command.problemIds().isEmpty() && !command.confirmImageDisclosure())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        imageProblemLinks.requireOwned(request.actorId(), inquiryId, attachmentId, false);
        return idempotencyService.execute(request, operationId -> {
            Inquiry inquiry = inquiryRepository.findByIdAndDeletedAtIsNull(inquiryId)
                    .filter(found -> found.getRequester().getId().equals(request.actorId()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            if (inquiry.getVersion() != command.expectedInquiryVersion()) {
                throw new BusinessException(ErrorCode.INQUIRY_VERSION_CONFLICT);
            }
            var source = imageProblemLinks.requireOwned(request.actorId(), inquiryId, attachmentId, true);
            imageProblemLinks.replace(request.actorId(), inquiryId, attachmentId, operationId, source,
                    command.expectedLinkRevision(), command.problemIds());
            inquiry.recordInput();
            analysis.resumeInterruptedAnalysis(inquiry, request.requestId());
            eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), source.messageId(), request.requestId()));
            return new ResourceRef(ResourceType.INQUIRY, inquiryId);
        });
    }

    /** 분석 대상만 변경한다. 기존 공개 범위와 티켓 상태는 건드리지 않는다. */
    public CommandResult selectImageAnalysisTargets(IdempotentRequest request, UUID inquiryId, UUID attachmentId,
            ImageAnalysisTargetCommand command) {
        if (command.problemIds().stream().distinct().count() != command.problemIds().size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        imageProblemLinks.requireOwned(request.actorId(), inquiryId, attachmentId, false);
        return idempotencyService.execute(request, operationId -> {
            Inquiry inquiry = commandAccess.lockOpenInquiry(request.actorId(), inquiryId, command.expectedInquiryVersion());
            if (inquiry.getCurrentRun() != null && InquiryAnalysisCoordinator.isActive(inquiry.getCurrentRun())) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "진행 중인 분석이 끝난 뒤 다시 시도해 주세요.");
            }
            var source = imageProblemLinks.requireOwned(request.actorId(), inquiryId, attachmentId, true);
            imageAnalysisTargets.replace(request.actorId(), inquiryId, attachmentId, operationId,
                    command.expectedAnalysisRevision(), command.problemIds());
            inquiry.recordInput();
            eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), source.messageId(), request.requestId()));
            return new ResourceRef(ResourceType.INQUIRY, inquiryId);
        });
    }

    /** 선택을 반영한 현재 입력으로 이미지 한 장의 새 분석을 접수한다. */
    public CommandResult startImageAnalysis(IdempotentRequest request, UUID inquiryId, UUID attachmentId,
            ImageAnalysisRunCommand command) {
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        imageProblemLinks.requireOwned(request.actorId(), inquiryId, attachmentId, false);
        return idempotencyService.execute(request, operationId -> {
            Inquiry inquiry = commandAccess.lockOpenInquiry(request.actorId(), inquiryId, command.expectedInquiryVersion());
            if (inquiry.getCurrentRun() != null && InquiryAnalysisCoordinator.isActive(inquiry.getCurrentRun())) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "진행 중인 분석이 끝난 뒤 다시 시도해 주세요.");
            }
            var selection = imageAnalysisTargets.requireSingle(request.actorId(), inquiryId, attachmentId,
                    command.expectedAnalysisRevision());
            UUID runId = analysis.startImageAnalysis(inquiry, attachmentId, selection, command.requestId());
            return new ResourceRef(ResourceType.RUN, runId);
        });
    }

}
