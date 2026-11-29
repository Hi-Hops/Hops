package com.hihops.hops.ticket.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.hihops.hops.agent.dto.AiRunRequest.StandardRequestBody;
import com.hihops.hops.agent.internal.ImagePublicationBoundary;
import com.hihops.hops.agent.service.ImageObservationInputs;
import com.hihops.hops.agent.service.ImageRunSafety;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.MessageStatus;
import com.hihops.hops.inquiry.domain.StandardRequest;
import com.hihops.hops.inquiry.repository.MessageRepository;
import com.hihops.hops.ticket.domain.Ticket;
import com.hihops.hops.ticket.dto.StandardRequestResponse.EvidenceStatementResponse;
import com.hihops.hops.ticket.dto.StandardRequestResponse.RequestDetailsResponse;
import com.hihops.hops.ticket.dto.StandardRequestResponse;
import com.hihops.hops.user.domain.Member;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class TicketStandardRequestReader {
    private final TicketStoredData data;
    private final TicketKnowledgeReader knowledge;
    private final MessageRepository messages;
    private final RelatedMessageProjector projector;
    private final ImageRunSafety imageSafety;
    private final ImageObservationInputs imageObservations;

    public StandardRequestResponse read(StandardRequest value, Member member) {
        return read(value, member, value.getInquiryProblem().getInquiry().getRequester().getId().equals(member.getId()));
    }

    public StandardRequestResponse readForPublication(StandardRequest value, Member member) {
        return read(value, member, false);
    }

    private StandardRequestResponse read(StandardRequest value, Member member, boolean owner) {
        var publicBody = owner ? null : publication(value);
        var visibleKnowledge = knowledge.visible(publicBody == null ? value.getRelatedKnowledge()
                : data.json(publicBody.knowledge()), member);
        var allowedIds = visibleKnowledge.stream().map(item -> item.id()).toList();
        var storedFacts = publicBody == null ? data.list(value.getConfirmedFacts(), EvidenceStatementResponse.class) : publicBody.confirmedFacts();
        var storedAssumptions = publicBody == null ? data.list(value.getAssumptions(), EvidenceStatementResponse.class) : publicBody.assumptions();
        var imageSources = new HashMap<UUID, String>();
        if (owner && Stream.concat(storedFacts.stream(), storedAssumptions.stream())
                .anyMatch(item -> !item.sourceImageObservationIds().isEmpty())) {
            var inquiry = value.getInquiryProblem().getInquiry();
            imageObservations.disclosed(inquiry.getId(), inquiry.getRequester().getId(), value.getInquiryProblem().getId())
                    .forEach(item -> imageSources.put(item.observationId(), item.text()));
        }
        if (!owner) storedFacts.forEach(item -> item.sourceImageObservationIds().forEach(id -> imageSources.put(id, item.text())));
        UUID candidate = value.getResponsibleSystem() == null ? null : value.getResponsibleSystem().getId();
        var candidates = data.parse(value.getSystemCandidates());
        List<UUID> evidence = List.of();
        if (!candidates.isArray()) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        for (var item : candidates) {
            if (candidate != null && candidate.toString().equals(item.path("systemId").asString(null))) {
                evidence = data.list(item.path("evidenceIds"), UUID.class);
            }
        }
        var sourceIds = Stream.concat(storedFacts.stream(), storedAssumptions.stream())
                .flatMap(item -> item.sourceMessageIds().stream()).collect(Collectors.toCollection(HashSet::new));
        sourceIds.addAll(evidence);
        var candidatesByMessage = messages.findAllById(sourceIds);
        var restricted = projector.restricted(candidatesByMessage);
        var allowedMessages = candidatesByMessage.stream()
                .filter(message -> !message.isDeleted() && message.getMessageStatus() == MessageStatus.COMPLETED
                        && message.getInquiry().getId().equals(value.getInquiryProblem().getInquiry().getId()))
                .filter(message -> projector.project(message, value.getInquiryProblem().getId(), List.of(), restricted).isPresent())
                .map(message -> message.getId()).collect(Collectors.toSet());
        var facts = storedFacts.stream().filter(item -> allowedMessages.containsAll(item.sourceMessageIds())
                && item.sourceImageObservationIds().stream().allMatch(id -> item.text().equals(imageSources.get(id)))
                && allowedIds.containsAll(item.knowledgeEvidenceIds())
                && (!item.sourceMessageIds().isEmpty() || !item.knowledgeEvidenceIds().isEmpty()
                    || !item.sourceImageObservationIds().isEmpty())).toList();
        var assumptions = storedAssumptions.stream().filter(item -> allowedMessages.containsAll(item.sourceMessageIds())
                && item.sourceImageObservationIds().stream().allMatch(id -> item.text().equals(imageSources.get(id)))
                && allowedIds.containsAll(item.knowledgeEvidenceIds())).toList();
        evidence = evidence.stream().filter(id -> allowedMessages.contains(id) || allowedIds.contains(id)).toList();
        String publicSummary = ImagePublicationBoundary.publicSummary(facts);
        return new StandardRequestResponse(value.getId(), value.getInquiryProblem().getId(), value.getInquiryVersion(),
                publicBody == null ? value.getSummary() : publicSummary, facts, assumptions,
                publicBody == null ? data.list(value.getMissingItems(), String.class) : publicBody.unknowns(),
                candidate, evidence, publicBody == null ? data.value(data.parse(value.getTypeDetail()), RequestDetailsResponse.class)
                    : publicBody.details(), visibleKnowledge);
    }

    /** 현재 공개 가능한 출처만으로 제목·본문을 함께 다시 구성한다. 저장 정본은 바꾸지 않는다. */
    public String publicTitle(Ticket ticket) {
        var body = publication(ticket.getStandardRequest());
        return body == null ? ticket.getTitle() : ImagePublicationBoundary.prefix(body.summary(), 200);
    }

    private StandardRequestBody publication(StandardRequest value) {
        var body = imageSafety.publication(value);
        if (body == null) return null;
        if (body.confirmedFacts().isEmpty()) return body;
        var sourceIds = body.confirmedFacts().stream().flatMap(f -> f.sourceMessageIds().stream()).collect(Collectors.toSet());
        var revisions = new HashMap<UUID, Integer>();
        for (var message : data.parse(value.getAgentRun().getInputSnapshot()).path("messages")) {
            if ("USER".equals(message.path("sender").asString())) revisions.put(UUID.fromString(message.path("id").asString()), message.path("revision").asInt());
        }
        var candidates = messages.findAllById(sourceIds);
        var restricted = projector.restricted(candidates);
        var text = new HashMap<UUID, String>();
        for (var message : candidates) {
            if (message.isDeleted() || message.getMessageStatus() != MessageStatus.COMPLETED
                    || !message.getInquiry().getId().equals(value.getInquiryProblem().getInquiry().getId())
                    || !Objects.equals(revisions.get(message.getId()), message.getRevision())) continue;
            projector.project(message, value.getInquiryProblem().getId(), List.of(), restricted)
                    .ifPresent(source -> text.put(message.getId(), source.content()));
        }
        var facts = body.confirmedFacts().stream().filter(f -> f.sourceMessageIds().stream().allMatch(id ->
                text.getOrDefault(id, "").contains(ImagePublicationBoundary.userQuote(f.text())))).toList();
        String summary = ImagePublicationBoundary.publicSummary(facts);
        var details = ImagePublicationBoundary.publicDetails(body.details(), facts, body.details().acceptanceCriteria());
        return new StandardRequestBody(summary, facts, body.assumptions(), body.unknowns(),
                body.responsibleSystemCandidateId(), body.responsibilityEvidenceIds(), details, body.knowledge());
    }

}
