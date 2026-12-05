package com.hihops.hops.inquiry.service;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.agent.domain.RunStatus;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.Inquiry;
import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.domain.MessagePayload;
import com.hihops.hops.inquiry.dto.ImageObservationResponseCommand.Decision;
import com.hihops.hops.inquiry.repository.ImageObservationRepository;
import com.hihops.hops.inquiry.repository.ImageObservationRepository.ResponseUpdate;
import com.hihops.hops.realtime.dto.MessageStoredEvent;

import jakarta.persistence.EntityManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 일반 채팅의 명확한 단일 관찰 응답만 저장한다. 입력 버전 증가와 분석 접수는 메시지 명령이 한 번만 수행한다. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class ImageChatObservationResponses {
    private static final String IMAGE_QUESTION_INTRO = "화면에서 파악한 내용이 맞는지 아래 이미지 관찰을 확인해 주세요.";
    private final ImageObservationRepository observations;
    private final GuideVisibility guides;
    private final JsonMapper mapper;
    private final EntityManager entities;
    private final ApplicationEventPublisher events;
    private final boolean enabled;

    public ImageChatObservationResponses(ImageObservationRepository observations, GuideVisibility guides,
            JsonMapper mapper, EntityManager entities, ApplicationEventPublisher events,
            @Value("${hops.image-attachments.enabled:false}") boolean enabled) {
        this.observations = observations;
        this.guides = guides;
        this.mapper = mapper;
        this.entities = entities;
        this.events = events;
        this.enabled = enabled;
    }

    public void apply(Inquiry inquiry, UUID actorId, UUID operationId, Message reply,
            @Nullable UUID replyToMessageId, @Nullable Message unanswered, boolean hasAttachments) {
        Optional<Decision> decision = decisionOf(reply.getContent());
        if (!enabled || decision.isEmpty() || hasAttachments || unanswered == null || replyToMessageId == null
                || !replyToMessageId.equals(unanswered.getId())) return;
        JsonNode payload = mapper.readTree(unanswered.getPayload());
        var current = inquiry.getCurrentRun();
        if (current == null || current.getRunStatus() != RunStatus.SUCCEEDED
                || !current.getId().toString().equals(payload.path("answerRunId").asString())
                || (!payload.path("guide").isNull() && !payload.path("guide").isMissingNode())
                || guides.viewOf(inquiry, unanswered).hidden()) return;
        JsonNode bundles = payload.path("questionBundles");
        if (!bundles.isArray() || bundles.size() != 1) return;
        JsonNode fields = bundles.get(0).path("requestedFields");
        if (!fields.isArray() || !fields.isEmpty()) return;
        var candidates = observations.visible(actorId, inquiry.getId(), Set.of(unanswered.getId()));
        if (candidates.size() != 1) return;
        var observation = candidates.getFirst();
        if (!"UNCONFIRMED".equals(observation.state())
                || !singleQuestion(unanswered.getContent(), bundles.get(0).path("text").asString(), observation.text())) return;
        var linked = mapper.readValue(reply.getPayload(), MessagePayload.class).problemIds(reply.getRevision());
        if (!linked.equals(List.of(observation.problemId()))) return;
        var locked = observations.lockVisible(actorId, inquiry.getId(), List.of(observation.id()));
        var row = locked.get(observation.id());
        if (row == null || row.revision() != observation.revision()) {
            throw new BusinessException(ErrorCode.OBSERVATION_VERSION_CONFLICT);
        }
        ResponseUpdate update = new ResponseUpdate(row.id(), row.revision(), decision.get().name());
        update(update);
        observations.appendChatResponse(update, operationId, actorId, reply.getId(), reply.getRevision(), unanswered.getRevision());
        events.publishEvent(MessageStoredEvent.of(inquiry.getId(), inquiry.getVersion(), unanswered.getId(), null));
    }

    /** 확인 근거였던 답변을 정정하면 이전 확인 상태를 재사용하지 않는다. */
    public void invalidateReply(Inquiry inquiry, UUID actorId, UUID operationId, Message reply, int previousRevision) {
        entities.flush();
        for (var row : observations.lockChatResponses(actorId, inquiry.getId(), reply.getId(), previousRevision)) {
            ResponseUpdate update = new ResponseUpdate(row.id(), row.revision(), Decision.UNKNOWN.name());
            update(update);
            observations.appendChatResponse(update, operationId, actorId, reply.getId(), reply.getRevision(), row.answerRevision());
            events.publishEvent(MessageStoredEvent.of(inquiry.getId(), inquiry.getVersion(), row.answerId(), null));
        }
    }

    private void update(ResponseUpdate update) {
        int[] changed = observations.updateResponses(List.of(update));
        if (changed.length != 1 || changed[0] != 1) throw new BusinessException(ErrorCode.OBSERVATION_VERSION_CONFLICT);
    }

    static Optional<Decision> decisionOf(String content) {
        String answer = content.strip().replaceAll("[\\s,.!~]+", "");
        return switch (answer) {
            case "네", "예", "넵", "맞아요", "맞습니다", "네맞아요", "예맞아요", "네맞습니다", "예맞습니다",
                    "그렇습니다", "네그렇습니다" -> Optional.of(Decision.CONFIRMED);
            case "아니요", "아니오", "아니에요", "아닙니다" -> Optional.of(Decision.INCORRECT);
            case "모르겠어요", "잘모르겠어요", "모르겠습니다", "잘모르겠습니다", "확실하지않아요" -> Optional.of(Decision.UNKNOWN);
            default -> Optional.empty();
        };
    }

    static boolean singleQuestion(String answer, String question, String observation) {
        String prompt = "화면에 ‘" + observation + "’가 보이나요?";
        if (!question.equals(prompt) && !question.equals(IMAGE_QUESTION_INTRO + "\n\n" + prompt)) return false;
        int start = answer.indexOf(question);
        if (start < 0 || start != answer.lastIndexOf(question)) return false;
        String rest = answer.substring(0, start) + answer.substring(start + question.length());
        return !rest.contains("?") && !rest.contains("？");
    }
}
