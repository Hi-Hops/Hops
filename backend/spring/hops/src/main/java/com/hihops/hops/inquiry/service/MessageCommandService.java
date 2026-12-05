package com.hihops.hops.inquiry.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
import com.hihops.hops.inquiry.domain.InquiryProblem;
import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.domain.MessagePayload;
import com.hihops.hops.inquiry.domain.MessageRevision;
import com.hihops.hops.inquiry.domain.MessageStatus;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.inquiry.dto.MessageProblemLinkCommand;
import com.hihops.hops.inquiry.dto.MessageReviseCommand;
import com.hihops.hops.inquiry.dto.MessageSendCommand;
import com.hihops.hops.inquiry.dto.SystemConfirmCommand;
import com.hihops.hops.inquiry.privacy.SensitiveTextMasker;
import com.hihops.hops.inquiry.repository.InquiryProblemRepository;
import com.hihops.hops.inquiry.repository.InquiryRepository;
import com.hihops.hops.inquiry.repository.MessageRepository;
import com.hihops.hops.inquiry.repository.MessageRevisionRepository;
import com.hihops.hops.inquiry.service.InquiryCommandAccess.ProblemScope;
import com.hihops.hops.itsystem.service.SystemQueryService;
import com.hihops.hops.realtime.dto.MessageStoredEvent;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 메시지 전송·정정 (WIRE_CONTRACT 12.2 POST /inquiries/{inquiryId}/messages, .../messages/{messageId}/revisions, 12.8 1~2번).
 *
 * <p>정정({@link #revise})은 같은 메시지의 원문을 바꾸고 차수를 1 올린다. 바꾸기 전 원문은 message_revision에 보존하고,
 * ID·순번·처음 requestId는 그대로다. 그 뒤는 전송과 같이 입력 버전을 올리고 이전 실행을 대체해 새 실행을 접수하며,
 * 대상 문제는 그 메시지에 연결된 문제다. 메시지 차수가 다르면 409 MESSAGE_REVISION_CONFLICT,
 * 이 문의의 USER 메시지가 아니면 404다.
 *
 * <p>문의 행을 잠그고 expectedInquiryVersion을 확인한 뒤 입력 버전을 1 올려 USER 메시지를 저장한다.
 * 진행 중인 문의면 같은 거래에서 이전 활성 실행(QUEUED·RUNNING)을 대체(CANCELLED, 외부 SUPERSEDED)하고,
 * 새 버전의 상담 실행을 접수한다(새 runId·answerMessageId, 불변 입력, currentRun 연결). 기존 티켓·질문 횟수는 유지한다.
 * 응답은 200 CommandReceipt·resource=INQUIRY이며 AI 답변 완료가 아니다. 같은 요청 키는 처음 결과를 돌려준다.
 *
 * <p>끝난 문의(RESOLVED·CLOSED)는 재오픈하지 않고 같은 현상을 새 문의로 받는다 (PRD 3.4, TARGET_CONTRACT 4절).
 * 해결 확인으로 상태가 바뀌어도 입력 버전은 그대로라 버전 검사만으로는 막히지 않으므로, 상태를 따로 보고 409 INVALID_STATE로 거절한다.
 *
 * <p>거절: 남의 문의·없는 문의 404, 버전이 다르면 409 INQUIRY_VERSION_CONFLICT, 끝난 문의는 409 INVALID_STATE,
 * 이 문의에서 보완할 수 없는 problemIds(남의 문제·해결된 문제·지원 범위 밖 문제)는 400 INVALID_INPUT.
 * 업무 거절은 REJECTED로 기록돼 같은 키로 다시 보내도 같은 오류다.
 *
 * <p>보완 대상 (WIRE_CONTRACT 12.6, TARGET_CONTRACT 4절): 직전 AI 질문·안내에 대상이 하나면 그 문제로 분석한다.
 * 답변 후보가 여럿이고 대상을 정할 수 없으면 pendingTarget으로 저장해 대상 선택을 기다린다.
 * {@link #linkProblems}(problem-links)가 원문을 바꾸지 않고 보완 대상이나 새 문제 분석을 확정하며 입력 버전을 1 올린다.
 * 대기 메시지는 대상이 정해질 때까지 AI 입력의 대화에서 빠지고 그 메시지 자체로는 분석하지 않는다. 다른 메시지의 분석은 막지 않는다.
 * 대상이 모두 이미 배정된 문제인 입력도 보완 정보일 뿐이라 자기 분석을 만들지 않는다(자동 새 티켓·재배정 없음).
 * 그래도 입력 버전은 올라가 진행 중이던 실행의 결과는 버려지므로, 그 실행의 대상은 새 실행으로 잇는다({@link InquiryAnalysisCoordinator}).
 *
 * <p>저장·정정·대상 확정한 메시지는 {@link MessageStoredEvent}로 문의 구독(SSE)에 commit 뒤 알린다.
 *
 * <p>이전 실행의 AI 서버 취소 전파는 AI 쪽 취소 API(#93)가 준비되면 commit 뒤 이벤트로 연결한다. 지금은 Spring에서만 대체한다.
 */
@Service
@RequiredArgsConstructor
public class MessageCommandService {

    private final IdempotencyService idempotencyService;
    private final AttachmentBindingService attachmentBindingService;
    private final ImageDisclosureIntents imageDisclosure;
    private final ImageProblemLinks imageProblemLinks;
    private final ImageAnalysisTargets imageAnalysisTargets;
    private final ImageChatObservationResponses imageChatResponses;
    private final InquiryCommandAccess commandAccess;
    private final InquiryAnalysisCoordinator analysis;
    private final InquiryRepository inquiryRepository;
    private final InquiryProblemRepository inquiryProblemRepository;
    private final MessageRepository messageRepository;
    private final MessageRevisionRepository messageRevisionRepository;
    private final ReportedSystemCorrections reportedSystemCorrections;
    private final SystemQueryService systemQueryService;
    private final ApplicationEventPublisher eventPublisher;
    private final JsonMapper jsonMapper;

    /** 트랜잭션 밖(Controller)에서 부른다. */
    public CommandResult send(IdempotentRequest request, UUID inquiryId, MessageSendCommand command) {
        // 같은 키 재확인도 현재 권한 검사 뒤에 한다 (WIRE_CONTRACT 12.1)
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        MessageSendCommand masked = new MessageSendCommand(command.requestId(), command.expectedInquiryVersion(),
                SensitiveTextMasker.mask(command.content()), command.problemIds(), command.attachmentIds(), command.discloseAttachmentIds());
        if (command.replyToMessageId() != null) masked.setReplyToMessageId(command.replyToMessageId());
        return idempotencyService.execute(request,
                operationId -> new ResourceRef(ResourceType.INQUIRY, sendMessage(request.actorId(), inquiryId, masked, operationId)));
    }

    /** 트랜잭션 밖(Controller)에서 부른다. */
    public CommandResult revise(IdempotentRequest request, UUID inquiryId, UUID messageId, MessageReviseCommand command) {
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        MessageReviseCommand masked = new MessageReviseCommand(command.requestId(), command.expectedInquiryVersion(),
                command.expectedMessageRevision(), SensitiveTextMasker.mask(command.content()));
        return idempotencyService.execute(request, operationId -> new ResourceRef(ResourceType.INQUIRY,
                reviseMessage(request.actorId(), inquiryId, messageId, masked, operationId)));
    }

    /** 트랜잭션 밖(Controller)에서 부른다. */
    public CommandResult linkProblems(IdempotentRequest request, UUID inquiryId, UUID messageId,
            MessageProblemLinkCommand command) {
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return idempotencyService.execute(request, operationId -> new ResourceRef(ResourceType.INQUIRY,
                confirmTargets(request.actorId(), inquiryId, messageId, command)));
    }

    /** 트랜잭션 밖(Controller)에서 부른다. */
    public CommandResult confirmSystem(IdempotentRequest request, UUID inquiryId, UUID problemId,
            SystemConfirmCommand command) {
        inquiryRepository.findByIdAndRequester_IdAndDeletedAtIsNull(inquiryId, request.actorId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return idempotencyService.execute(request, operationId -> new ResourceRef(ResourceType.INQUIRY,
                selectSystem(request.actorId(), inquiryId, problemId, command)));
    }

    private UUID sendMessage(UUID requesterId, UUID inquiryId, MessageSendCommand command, UUID operationId) {
        Inquiry inquiry = commandAccess.lockOpenInquiry(requesterId, inquiryId, command.expectedInquiryVersion());
        List<UUID> problemIds = command.problemIds().stream().distinct().toList();
        ProblemScope scope = commandAccess.scopeOf(inquiryId);
        if (!scope.linkable().containsAll(problemIds)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "보완할 수 있는 문제가 아닙니다.");
        }
        var correction = correctionOf(command.content());
        boolean pending = false;
        List<UUID> links = problemIds;
        Optional<Message> answer = unansweredAiMessage(inquiryId);
        if (correction.isPresent() && problemIds.size() != 1 && !scope.linkable().isEmpty()) {
            // 정정문이 어느 기존 문제를 뜻하는지 추측하지 않는다.
            pending = scope.linkable().size() > 1;
            problemIds = pending ? List.of() : List.copyOf(scope.linkable());
            links = problemIds;
        } else if (problemIds.isEmpty()) {
            List<UUID> replied = answer.map(message -> repliedProblems(message, scope)).orElseGet(List::of);
            if (replied.size() == 1) {
                problemIds = replied;
                links = replied;
            } else if (scope.linkable().size() > 1) {
                pending = true;
            } else if (!scope.assigned().isEmpty()) {
                problemIds = List.copyOf(scope.linkable());
                links = problemIds;
            } else if (scope.linkable().size() == 1 && answer.isPresent()) {
                links = List.copyOf(scope.linkable());
            }
        }

        inquiry.recordInput();
        int sequenceNo = Math.incrementExact(messageRepository.findLastSequenceNo(inquiryId));
        Message message = messageRepository.saveAndFlush(new Message(inquiry, sequenceNo, SenderType.USER,
                command.content(),
                UserMessagePayload.withReplyTo(jsonMapper,
                        UserMessagePayload.json(jsonMapper, command.requestId(), null, links, command.content(), pending),
                        command.replyToMessageId()),
                MessageStatus.COMPLETED));
        correction.ifPresent(replacement -> reportedSystemCorrections.apply(message, replacement));
        attachmentBindingService.bind(requesterId, message.getId(), command.attachmentIds());
        imageDisclosure.remember(requesterId, message.getId(), operationId, command.attachmentIds(), command.discloseAttachmentIds());
        if (!pending) imageChatResponses.apply(inquiry, requesterId, operationId, message, command.replyToMessageId(),
                answer.orElse(null), command.attachmentIds() != null && !command.attachmentIds().isEmpty());
        analysis.continueAnalysis(inquiry, message, problemIds, scope, command.requestId(), false);
        eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), message.getId(),
                command.requestId()));
        return inquiry.getId();
    }

    private UUID reviseMessage(UUID requesterId, UUID inquiryId, UUID messageId, MessageReviseCommand command,
            UUID operationId) {
        Inquiry inquiry = commandAccess.lockOpenInquiry(requesterId, inquiryId, command.expectedInquiryVersion());
        Message message = commandAccess.userMessage(inquiryId, messageId);
        if (message.getRevision() != command.expectedMessageRevision()) {
            throw new BusinessException(ErrorCode.MESSAGE_REVISION_CONFLICT);
        }
        attachmentBindingService.validateRevisedContent(messageId, command.content());

        int previousRevision = message.getRevision();
        String previousContent = message.getContent();
        messageRevisionRepository.save(new MessageRevision(message, previousRevision, previousContent));
        message.revise(command.content(), UserMessagePayload.revised(jsonMapper, message.getPayload(), previousRevision,
                previousContent, Math.incrementExact(previousRevision), command.content(), command.requestId()));
        imageProblemLinks.invalidateForRevision(requesterId, inquiryId, messageId, Math.incrementExact(previousRevision), operationId);
        imageAnalysisTargets.invalidateForRevision(requesterId, messageId, Math.incrementExact(previousRevision), operationId);
        inquiry.recordInput();
        imageChatResponses.invalidateReply(inquiry, requesterId, operationId, message, previousRevision);
        // 그 사이 삭제된 문제는 대상에서 뺀다. 대기 중인 메시지를 정정하면 계속 대상 선택을 기다린다
        ProblemScope scope = commandAccess.scopeOf(inquiryId);
        List<UUID> problemIds = jsonMapper.readValue(message.getPayload(), MessagePayload.class)
                .problemIds(message.getRevision()).stream().filter(scope.linkable()::contains).toList();
        correctionOf(message.getContent()).ifPresent(replacement -> reportedSystemCorrections.apply(message, replacement));
        analysis.continueAnalysis(inquiry, message, problemIds, scope, command.requestId(), false);
        // 정정도 저장 알림이다. requestId는 이 정정 요청이다 (WIRE_CONTRACT 12.4 "저장 메시지·정정")
        eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), message.getId(),
                command.requestId()));
        return inquiry.getId();
    }

    private UUID confirmTargets(UUID requesterId, UUID inquiryId, UUID messageId, MessageProblemLinkCommand command) {
        boolean newProblem = Boolean.TRUE.equals(command.newProblem());
        if (newProblem != command.problemIds().isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "보완할 기존 문제 또는 새 문제 분석을 선택해 주세요.");
        }
        Inquiry inquiry = commandAccess.lockOpenInquiry(requesterId, inquiryId, command.expectedInquiryVersion());
        Message message = commandAccess.userMessage(inquiryId, messageId);
        if (!jsonMapper.readValue(message.getPayload(), MessagePayload.class).isPendingTarget()) {
            // 이미 연결된 메시지를 임의로 다시 잇지 않는다 (WIRE_CONTRACT 12.6)
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 보완 대상이 정해진 메시지입니다.");
        }
        List<UUID> problemIds = command.problemIds().stream().distinct().toList();
        ProblemScope scope = commandAccess.scopeOf(inquiryId);
        if (!scope.linkable().containsAll(problemIds)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "보완할 수 있는 문제가 아닙니다.");
        }

        var correction = newProblem ? Optional.<ReportedSystemCorrections.Replacement>empty()
                : correctionOf(message.getContent());
        if (correction.isPresent() && problemIds.size() != 1) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "보고 시스템을 정정할 문제를 한 건 선택해 주세요.");
        }
        message.updatePayload(UserMessagePayload.confirmed(jsonMapper, message.getPayload(), message.getRevision(),
                message.getContent(), problemIds));
        inquiry.recordInput();
        correction.ifPresent(replacement -> reportedSystemCorrections.apply(message, replacement));
        analysis.continueAnalysis(inquiry, message, problemIds, scope, command.requestId(), newProblem);
        // 원문은 그대로지만 문제 연결이 바뀌었으므로 다시 조회하게 알린다
        eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), message.getId(),
                command.requestId()));
        return inquiry.getId();
    }

    /**
     * 보고 시스템이 정해지지 않은 문제에 문의자가 고른 시스템을 저장하고, 그 문제를 대상으로 새 분석을 접수한다
     * (WIRE_CONTRACT 12.2 system-confirmations, TARGET_CONTRACT 3·4절). 입력 버전을 1 올리고 질문 수는 그대로다.
     * 새 메시지는 만들지 않고 선택을 문제에 연결된 원문의 정정 기록으로 남긴다({@link ReportedSystemCorrections#confirm}).
     * 진행 중이던 분석은 대체하되 그 대상은 새 실행에 잇는다({@link InquiryAnalysisCoordinator}).
     */
    private UUID selectSystem(UUID requesterId, UUID inquiryId, UUID problemId, SystemConfirmCommand command) {
        Inquiry inquiry = commandAccess.lockOpenInquiry(requesterId, inquiryId, command.expectedInquiryVersion());
        InquiryProblem problem = inquiryProblemRepository.findById(problemId)
                .filter(found -> !found.isDeleted() && found.getInquiry().getId().equals(inquiryId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        var system = systemQueryService.findSupportedSystems().stream()
                .filter(supported -> supported.id().equals(command.systemId())).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT, "지원 시스템을 선택해 주세요."));
        ProblemScope scope = commandAccess.scopeOf(inquiryId);
        inquiry.recordInput();
        Message source = reportedSystemCorrections.confirm(inquiry, problem, system);
        problem.resumeAfterSystemSelection();
        inquiryProblemRepository.flush();
        analysis.continueAnalysis(inquiry, source, List.of(problemId), scope, command.requestId(), false);
        eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), source.getId(),
                command.requestId()));
        return inquiry.getId();
    }

    private Optional<ReportedSystemCorrections.Replacement> correctionOf(String content) {
        if (!content.contains("아니라") && !content.contains("아니고")) {
            return Optional.empty();
        }
        return ReportedSystemCorrections.parse(content, systemQueryService.findSupportedSystems());
    }

    /**
     * 대상 없이 보낸 메시지가 답하는 문제. 가장 최근 AI 메시지 뒤의 첫 사용자 메시지일 때만 정한다. 그 AI 메시지가
     * 질문(questionBundles)하거나 안내(guide)한 문제 중 아직 보완할 수 있는 문제를 돌려준다.
     *
     * <p>그 AI 메시지 뒤에 이미 사용자 메시지가 있으면 그 질문은 답을 받았으므로 잇지 않는다. AI 답변이 생성 중이거나 실패해 직전 AI
     * 메시지가 바뀌지 않은 사이 보낸 다른 이야기를 지난 질문의 문제에 묶지 않기 위해서다.
     *
     * <p>AI는 문제에 연결된 메시지만 그 문제의 사실 출처로 쓸 수 있다(AI rules/progress.py get_problem_message_ids). 질문에 답한
     * 메시지를 잇지 않으면 그 답을 인용한 분석이 출처 검증에서 거절돼 실행이 INVALID_OUTPUT으로 끝난다.
     */
    private List<UUID> repliedProblems(Message answer, ProblemScope scope) {
        Set<UUID> replied = new LinkedHashSet<>();
        JsonNode payload = jsonMapper.readTree(answer.getPayload());
        payload.path("questionBundles").forEach(bundle -> addProblem(replied, bundle.path("problemId")));
        addProblem(replied, payload.path("guide").path("problemId"));
        replied.retainAll(scope.linkable());
        return List.copyOf(replied);
    }

    private Optional<Message> unansweredAiMessage(UUID inquiryId) {
        Optional<Message> latestAnswer = messageRepository
                .findFirstByInquiry_IdAndSenderTypeAndMessageStatusAndDeletedAtIsNullOrderBySequenceNoDesc(
                        inquiryId, SenderType.AI, MessageStatus.COMPLETED);
        return latestAnswer.filter(answer -> !messageRepository
                .existsByInquiry_IdAndSenderTypeAndSequenceNoGreaterThanAndDeletedAtIsNull(
                        inquiryId, SenderType.USER, answer.getSequenceNo()));
    }

    private static void addProblem(Set<UUID> problems, JsonNode id) {
        if (id.isString()) {
            try {
                problems.add(UUID.fromString(id.asString()));
            } catch (IllegalArgumentException ignored) {
                // 형식이 맞지 않는 예전 기록은 연결 근거로 쓰지 않는다
            }
        }
    }

}
