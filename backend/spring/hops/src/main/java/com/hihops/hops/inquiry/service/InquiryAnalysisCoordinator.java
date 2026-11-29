package com.hihops.hops.inquiry.service;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.agent.domain.AgentRun;
import com.hihops.hops.agent.domain.RunStatus;
import com.hihops.hops.agent.repository.AgentRunRepository;
import com.hihops.hops.agent.service.AgentRunQueued;
import com.hihops.hops.agent.service.AnalysisInputFactory;
import com.hihops.hops.agent.service.AnalysisRunProperties;
import com.hihops.hops.agent.service.InputProblemReader;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.Inquiry;
import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.domain.MessagePayload;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.inquiry.repository.MessageRepository;
import com.hihops.hops.inquiry.service.InquiryCommandAccess.ProblemScope;
import com.hihops.hops.itsystem.service.SystemQueryService;
import com.hihops.hops.realtime.dto.MessageStoredEvent;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 현재 입력 버전의 분석 대체·재개·실행 접수를 담당한다. 외부 호출은 commit 뒤 수행한다. */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class InquiryAnalysisCoordinator {
    private final InquiryCommandAccess commandAccess;
    private final AgentRunRepository agentRunRepository;
    private final MessageRepository messageRepository;
    private final InputProblemReader inputProblemReader;
    private final AnalysisInputFactory analysisInputFactory;
    private final AnalysisRunProperties runProperties;
    private final SystemQueryService systemQueryService;
    private final ApplicationEventPublisher eventPublisher;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    /**
     * 입력이 바뀐 뒤 분석을 이어 갈지 정한다. 진행 중인 이전 실행은 입력 버전이 바뀌면 대체한다.
     * <ul>
     *   <li>이번 입력의 자기 분석: 시작 메시지가 대기 중이거나 대상이 모두 배정된 문제면 없다(보완 정보). 그 밖에는 이번 대상으로 분석한다.</li>
     *   <li>멈춘 분석(이번에 대체한 실행, 또는 대체만 되고 다시 접수되지 않은 현재 실행)이 있으면 그 대상을 새 실행에 합친다.
     *       보완 전용 입력 때문에 다른 문제의 분석이 사라지지 않게 한다. 그 사이 해결·범위 밖이 된 문제는 잇지 않는다.</li>
     *   <li>새 문제만 분석하는 입력과 기존 문제 대상 분석은 합칠 수 없어 충돌한 명령을 거절한다.
     *       입력 저장과 같은 트랜잭션이므로 거절하면 메시지·대상 선택과 입력 버전도 롤백된다.</li>
     * </ul>
     *
     * @param requestId 이 입력을 저장한 공개 명령. 새 실행을 접수하면 그 실행의 접수 명령으로 기록한다
     */
    public void resumeAfterImageResponse(Inquiry inquiry, Message trigger, List<UUID> problemIds, UUID requestId) {
        continueAnalysis(inquiry, trigger, problemIds, commandAccess.scopeOf(inquiry.getId()), requestId, false);
    }

    public void continueAnalysis(Inquiry inquiry, Message trigger, List<UUID> problemIds, ProblemScope scope,
            UUID requestId, boolean newProblem) {
        Instant now = clock.instant();
        AgentRun previous = inquiry.getCurrentRun();
        Optional<InterruptedAnalysis> interrupted = interruptedAnalysis(previous);
        boolean pending = jsonMapper.readValue(trigger.getPayload(), MessagePayload.class).isPendingTarget();
        boolean ownAnalysis = !pending && (problemIds.isEmpty() || !scope.assigned().containsAll(problemIds));
        if (previous != null && isActive(previous)) {
            boolean replacingNewAnalysis = ownAnalysis && !problemIds.isEmpty()
                    && interrupted.map(InterruptedAnalysis::newMessageIds).isPresent();
            if (newProblem || replacingNewAnalysis) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "진행 중인 분석이 끝난 뒤 다시 시도해 주세요.");
            }
            previous.finish(RunStatus.CANCELLED, now);
        }
        if (newProblem) {
            startAnalysis(inquiry, trigger, List.of(), Set.of(trigger.getId()), now, requestId);
            return;
        }
        if (interrupted.isEmpty()) {
            if (ownAnalysis) {
                startAnalysis(inquiry, trigger, problemIds, null, now, requestId);
            }
            return;
        }
        var prior = interrupted.get();
        if (prior.newMessageIds() != null && (!ownAnalysis || problemIds.isEmpty())) {
            // 기존 문제 없이 시작한 분석의 원문만 이어 가고, 대기 중인 답변은 제외한다.
            Set<UUID> sources = new LinkedHashSet<>(prior.newMessageIds());
            if (ownAnalysis) sources.add(trigger.getId());
            startAnalysis(inquiry, trigger, List.of(), sources, now, requestId);
            return;
        }
        // 대상 없이 하던 분석이 멈췄으면 대상 없이 다시 한다
        if (prior.problemIds().isEmpty()) {
            startAnalysis(inquiry, trigger, ownAnalysis ? problemIds : List.of(), null, now, requestId);
            return;
        }
        Set<UUID> targets = new LinkedHashSet<>();
        if (ownAnalysis) {
            targets.addAll(problemIds);
        }
        prior.problemIds().stream().filter(scope.linkable()::contains).forEach(targets::add);
        if (!targets.isEmpty()) {
            startAnalysis(inquiry, trigger, List.copyOf(targets), null, now, requestId);
        }
    }

    /** 공개 범위 변경만으로 새 업무를 만들지 않고 현재 진행 중이던 분석 대상만 이어 간다. */
    public void resumeInterruptedAnalysis(Inquiry inquiry, UUID requestId) {
        AgentRun previous = inquiry.getCurrentRun();
        if (previous == null || !isActive(previous)) return;
        InterruptedAnalysis interrupted = interruptedAnalysis(previous).orElseThrow();
        List<UUID> targets = interrupted.problemIds();
        Message trigger = previous.getTriggerMessage();
        if (trigger == null || trigger.isDeleted() || trigger.getSenderType() != SenderType.USER
                || !trigger.getInquiry().getId().equals(inquiry.getId())) {
            throw new BusinessException(ErrorCode.INVALID_STATE);
        }
        Instant now = clock.instant();
        previous.finish(RunStatus.CANCELLED, now);
        if (targets.isEmpty()) {
            startAnalysis(inquiry, trigger, List.of(), interrupted.newMessageIds(), now, requestId);
        } else {
            Set<UUID> allowed = commandAccess.scopeOf(inquiry.getId()).linkable();
            List<UUID> remaining = targets.stream().filter(allowed::contains).distinct().toList();
            if (!remaining.isEmpty()) startAnalysis(inquiry, trigger, remaining, null, now, requestId);
        }
    }

    /**
     * 이번 입력으로 멈추는 분석의 대상 문제. 진행 중인 현재 실행, 또는 대체만 되고 다시 접수되지 않은 현재 실행이다
     * (새 실행을 접수하면 currentRun이 바뀌므로 대체된 실행이 현재 실행으로 남아 있으면 이어 가지 못한 것이다).
     * 비어 있으면 멈추는 분석이 없다. 기존 문제 없이 시작한 분석은 원문 ID도 보존한다.
     */
    private Optional<InterruptedAnalysis> interruptedAnalysis(@Nullable AgentRun run) {
        if (run == null || (!isActive(run) && run.getRunStatus() != RunStatus.CANCELLED)) {
            return Optional.empty();
        }
        JsonNode input = jsonMapper.readTree(run.getInputSnapshot());
        List<UUID> targets = input.path("problemIds").valueStream()
                .map(id -> UUID.fromString(id.asString())).toList();
        Set<UUID> newMessageIds = null;
        if (input.path("problems").isArray() && input.path("problems").isEmpty()) {
            newMessageIds = input.path("messages").valueStream()
                    .map(message -> UUID.fromString(message.path("id").asString())).collect(Collectors.toSet());
        }
        return Optional.of(new InterruptedAnalysis(targets, newMessageIds));
    }

    private record InterruptedAnalysis(List<UUID> problemIds, @Nullable Set<UUID> newMessageIds) {
    }

    static boolean isActive(AgentRun run) {
        return run.getRunStatus() == RunStatus.QUEUED || run.getRunStatus() == RunStatus.RUNNING;
    }

    /**
     * 새 입력 버전의 실행을 접수한다: 새 실행·불변 입력 → currentRun 연결 → 시작 메시지에 접수 명령 기록 → commit 뒤 전달.
     * 대기 메시지(보완 대상 미정)는 대상이 정해질 때까지 AI 입력의 대화에서 뺀다.
     */
    private void startAnalysis(Inquiry inquiry, Message trigger, List<UUID> problemIds,
            @Nullable Set<UUID> newMessageIds, Instant now, UUID requestId) {
        AgentRun run = agentRunRepository.saveAndFlush(new AgentRun(inquiry, trigger, inquiry.getVersion(), "{}",
                runProperties.modelVersion(), runProperties.promptVersion(), runProperties.schemaVersion()));
        List<Message> messages = messageRepository.findAllCompletedInOrder(inquiry.getId()).stream()
                .filter(message -> !jsonMapper.readValue(message.getPayload(), MessagePayload.class).isPendingTarget())
                .filter(message -> newMessageIds == null || newMessageIds.contains(message.getId()))
                .toList();
        var problems = newMessageIds == null ? inputProblemReader.read(inquiry, problemIds) : InputProblemReader.ProblemInputs.NONE;
        run.prepareInput(analysisInputFactory.snapshot(run, inquiry, messages, problems,
                problemIds, systemQueryService.findSupportedSystems(), now));
        trigger.updatePayload(UserMessagePayload.withRun(jsonMapper, trigger.getPayload(), run.getId(), requestId));
        inquiry.resumeAnalysis(run);
        eventPublisher.publishEvent(new AgentRunQueued(run.getId()));
    }

    public UUID startImageAnalysis(Inquiry inquiry, UUID attachmentId, ImageAnalysisTargets.Selected selection, UUID requestId) {
        UUID inquiryId = inquiry.getId();
        ProblemScope scope = commandAccess.scopeOf(inquiryId);
        if (!scope.linkable().contains(selection.problemId()) || scope.assigned().contains(selection.problemId())) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "현재 이 문제는 이미지 재분석을 시작할 수 없습니다.");
        }
        Message trigger = commandAccess.userMessage(inquiryId, selection.messageId());
        if (jsonMapper.readValue(trigger.getPayload(), MessagePayload.class).isPendingTarget()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "메시지의 대상을 먼저 확인해 주세요.");
        }
        Instant now = clock.instant();
        List<UUID> targets = List.of(selection.problemId());
        var problems = inputProblemReader.read(inquiry, targets);
        List<Message> messages = messageRepository.findAllCompletedInOrder(inquiryId).stream()
                .filter(message -> !jsonMapper.readValue(message.getPayload(), MessagePayload.class).isPendingTarget())
                .toList();
        AgentRun run = agentRunRepository.saveAndFlush(new AgentRun(inquiry, trigger, inquiry.getVersion(), "{}",
                runProperties.modelVersion(), runProperties.promptVersion(), runProperties.schemaVersion()));
        run.prepareInput(analysisInputFactory.snapshotForImage(run, inquiry, messages, problems, targets,
                systemQueryService.findSupportedSystems(), now, attachmentId));
        trigger.updatePayload(UserMessagePayload.withRun(jsonMapper, trigger.getPayload(), run.getId(), requestId));
        inquiry.resumeAnalysis(run);
        eventPublisher.publishEvent(new AgentRunQueued(run.getId()));
        eventPublisher.publishEvent(MessageStoredEvent.of(inquiryId, inquiry.getVersion(), trigger.getId(), requestId));
        return run.getId();
    }
}
