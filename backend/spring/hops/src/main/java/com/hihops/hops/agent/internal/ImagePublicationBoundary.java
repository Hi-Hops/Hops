package com.hihops.hops.agent.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.hihops.hops.agent.dto.AiRunRequest;
import com.hihops.hops.agent.service.ImageEvidenceValidator;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.ticket.dto.StandardRequestResponse.AcceptanceCriterionResponse;
import com.hihops.hops.ticket.dto.StandardRequestResponse.EvidenceStatementResponse;
import com.hihops.hops.ticket.dto.StandardRequestResponse.RequestDetailsResponse;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.json.JsonMapper;

/** Inquiry의 비공개 자유 문구를 업무 저장으로 승격하지 않는 서버 측 공개 경계. */
@Component
@RequiredArgsConstructor
public class ImagePublicationBoundary {
    public static final String UNKNOWN = "확인되지 않은 이미지 해석은 업무 전달 내용에서 제외했습니다.";
    public static final String EMPTY_SUMMARY = "이미지 문의 확인 요청";
    private static final List<String> LABELS = List.of("보고 시스템", "하려던 업무·화면", "현재 진행 방식", "기대한 동작", "실제 동작",
            "발생 시점", "필요한 기능·권한", "업무 목적", "바라는 변경");
    private final ImageEvidenceValidator observations;
    private final JsonMapper mapper;

    public static boolean required(AiRunRequest input) {
        return "CONFIRMED_IMAGE_V1".equals(input.publicationPolicy()) || !input.imageObservationContext().isEmpty() || input.messages().stream()
                .anyMatch(m -> m.imageAttachments() != null && !m.imageAttachments().isEmpty());
    }

    public void validate(TicketCreationCommand command, AiRunRequest input, Set<UUID> allowedMessages) {
        var privateIds = Stream.concat(command.problem().facts().stream(), command.problem().assumptions().stream())
                .flatMap(f -> f.sourceImageObservationIds().stream()).collect(Collectors.toSet());
        if (!privateIds.isEmpty()) {
            var privateContext = observations.current(mapper.valueToTree(input), privateIds);
            for (var fact : Stream.concat(command.problem().facts().stream(), command.problem().assumptions().stream()).toList()) {
                TicketCreationValidator.require(Set.copyOf(fact.sourceImageObservationIds()).size() == fact.sourceImageObservationIds().size());
                for (UUID id : fact.sourceImageObservationIds()) {
                    var item = privateContext.get(id);
                    TicketCreationValidator.require(item != null && "CONFIRMED".equals(item.state())
                            && item.problemId().toString().equals(command.problem().problemRef()) && item.text().equals(fact.text()));
                }
            }
        }
        if (!required(input)) return;
        var original = command.problem();
        var snapshot = command.proposal().standardRequestSnapshot();
        var p = new TicketCreationCommand.Problem(original.problemRef(), snapshot.summary(), original.intent(),
                original.processingType(), original.reportedSystemCandidateId(), snapshot.confirmedFacts(),
                snapshot.assumptions(), snapshot.unknowns(), snapshot.details());
        var publicIds = p.facts().stream().flatMap(f -> f.sourceImageObservationIds().stream()).collect(Collectors.toSet());
        var context = observations.published(mapper.valueToTree(input), publicIds);
        Map<UUID, List<String>> userText = input.messages().stream()
                .filter(m -> m.sender() == SenderType.USER && allowedMessages.contains(m.id()))
                .collect(Collectors.toMap(AiRunRequest.InputMessage::id, m -> sourceRanges(m, p.problemRef()).stream()
                    .map(span -> m.content().substring(m.content().offsetByCodePoints(0, span.start()),
                        m.content().offsetByCodePoints(0, span.end()))).toList()));
        for (var fact : p.facts()) {
            TicketCreationValidator.require(fact.knowledgeEvidenceIds().isEmpty());
            if (!fact.sourceImageObservationIds().isEmpty()) {
                TicketCreationValidator.require(fact.sourceMessageIds().isEmpty()
                        && Set.copyOf(fact.sourceImageObservationIds()).size() == fact.sourceImageObservationIds().size());
                for (UUID id : fact.sourceImageObservationIds()) {
                    var image = context.get(id);
                    TicketCreationValidator.require(image != null && "CONFIRMED".equals(image.state())
                            && image.problemId().toString().equals(p.problemRef()) && image.text().equals(fact.text()));
                }
            } else {
                String quote = userQuote(fact.text());
                TicketCreationValidator.require(!quote.isBlank() && !fact.sourceMessageIds().isEmpty()
                        && fact.sourceMessageIds().stream().allMatch(id -> userText.getOrDefault(id, List.of()).stream().anyMatch(text -> text.contains(quote))));
            }
        }
        String summary = publicSummary(p.facts());
        TicketCreationValidator.require(summary.equals(p.summary()) && prefix(summary, 200).equals(command.proposal().title())
                && p.assumptions().isEmpty() && p.unknowns().equals(List.of(UNKNOWN))
                && expectedDetails(original, input, p.facts()).equals(p.details()));
        for (var link : command.messageLinks()) {
            var message = input.messages().stream().filter(m -> m.id().equals(link.messageId())).findFirst().orElseThrow();
            var allowed = sourceRanges(message, p.problemRef());
            for (var span : link.spans()) TicketCreationValidator.require(allowed.stream()
                    .anyMatch(range -> range.start() <= span.start() && span.end() <= range.end()));
        }
    }

    public static List<AiRunRequest.SourceSpan> sourceRanges(AiRunRequest.InputMessage message, String ref) {
        if (message.sender() != SenderType.USER) return List.of();
        int length = message.content().codePointCount(0, message.content().length());
        if (ref.startsWith("new:") && message.problemIds().isEmpty()) return length > 0 ? List.of(new AiRunRequest.SourceSpan(0, length)) : List.of();
        var ranges = message.problemSpans().stream().filter(group -> group.problemId().toString().equals(ref))
                .flatMap(group -> group.spans().stream()).sorted(Comparator.comparingInt(AiRunRequest.SourceSpan::start)).toList();
        var merged = new ArrayList<AiRunRequest.SourceSpan>();
        for (var span : ranges) {
            TicketCreationValidator.require(span.start() >= 0 && span.start() < span.end() && span.end() <= length);
            if (!merged.isEmpty() && span.start() <= merged.getLast().end()) {
                var prior = merged.removeLast();
                merged.add(new AiRunRequest.SourceSpan(prior.start(), Math.max(prior.end(), span.end())));
            } else merged.add(span);
        }
        return List.copyOf(merged);
    }

    private static RequestDetailsResponse expectedDetails(TicketCreationCommand.Problem original, AiRunRequest input,
            List<EvidenceStatementResponse> facts) {
        var d = original.details();
        var criteria = input.problems().stream().filter(p -> p.id().toString().equals(original.problemRef()) && p.standardRequest() != null)
                .flatMap(p -> p.standardRequest().details().acceptanceCriteria().stream())
                .filter(c -> "CONFIRMED".equals(c.confirmation())).toList();
        return publicDetails(d, facts, criteria);
    }

    public static RequestDetailsResponse publicDetails(RequestDetailsResponse d,
            List<EvidenceStatementResponse> facts,
            List<AcceptanceCriterionResponse> criteria) {
        return new RequestDetailsResponse(publicValue("하려던 업무·화면", d.taskOrScreen(), facts),
                publicValue("필요한 기능·권한", d.requestedAccess(), facts), publicValue("업무 목적", d.businessPurpose(), facts),
                publicValue("기대한 동작", d.expectedBehavior(), facts), publicValue("실제 동작", d.actualBehavior(), facts),
                publicValue("발생 시점", d.occurredAt(), facts), publicValue("현재 진행 방식", d.currentWorkflow(), facts),
                publicValue("바라는 변경", d.desiredChange(), facts), criteria);
    }

    private static String publicValue(String label, String value,
            List<EvidenceStatementResponse> facts) {
        return value != null && facts.stream().anyMatch(f -> !f.sourceMessageIds().isEmpty() && f.text().equals(label + ": " + value))
                ? value : null;
    }

    public static String userQuote(String text) {
        for (String label : LABELS) if (text.startsWith(label + ": ")) return text.substring(label.length() + 2);
        return text;
    }

    public static String prefix(String value, int maximum) {
        return value.substring(0, value.offsetByCodePoints(0, Math.min(maximum, value.codePointCount(0, value.length()))));
    }

    public static String publicSummary(List<EvidenceStatementResponse> facts) {
        return facts.isEmpty() ? EMPTY_SUMMARY : prefix(facts.stream().map(f -> f.text()).collect(Collectors.joining("\n")), 4000);
    }
}
