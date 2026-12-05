package com.hihops.hops.agent.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import com.hihops.hops.agent.domain.AgentRun;
import com.hihops.hops.agent.dto.AiRunRequest.StandardRequestBody;
import com.hihops.hops.agent.internal.ImagePublicationBoundary;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.domain.StandardRequest;
import com.hihops.hops.ticket.dto.StandardRequestResponse.RequestDetailsResponse;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 이미지 공개본의 현재 출처를 재검증하고 이전 실행의 비공개 내용을 분리한다. */
@Component
@RequiredArgsConstructor
public class ImageRunSafety {
    private final JsonMapper mapper;
    private final ImageInputProvenanceGuard imageProvenance;
    private final ImageEvidenceValidator observations;

    /** 불변 저장본에서 현재 확인된 관찰만 남긴다. 업무 접근 권한과는 별개다. */
    public @Nullable StandardRequestBody publication(StandardRequest standard) {
        if (standard.getPublicationSnapshot() == null) {
            try {
                requireTextOnly(standard.getAgentRun());
                return null;
            } catch (BusinessException unavailable) {
                var details = new RequestDetailsResponse(
                        null, null, null, null, null, null, null, null, List.of());
                return new StandardRequestBody(ImagePublicationBoundary.EMPTY_SUMMARY,
                        List.of(), List.of(), List.of(ImagePublicationBoundary.UNKNOWN),
                        standard.getResponsibleSystem() == null ? null : standard.getResponsibleSystem().getId(),
                        List.of(), details, List.of());
            }
        }
        var body = mapper.readValue(standard.getPublicationSnapshot(), StandardRequestBody.class);
        var ids = body.confirmedFacts().stream().flatMap(f -> f.sourceImageObservationIds().stream())
                .collect(Collectors.toSet());
        var current = observations.stillConfirmed(read(standard.getAgentRun().getInputSnapshot()), standard.getInquiryProblem().getId(), ids);
        var text = new HashMap<UUID, String>();
        for (var item : read(standard.getAgentRun().getInputSnapshot()).path("imageObservationContext")) {
            text.put(UUID.fromString(item.path("observationId").asString()), item.path("text").asString());
        }
        var facts = body.confirmedFacts().stream().filter(f -> f.sourceImageObservationIds().stream()
                .allMatch(id -> current.contains(id) && f.text().equals(text.get(id)))).toList();
        return new StandardRequestBody(ImagePublicationBoundary.publicSummary(facts), facts, body.assumptions(),
                body.unknowns(), body.responsibleSystemCandidateId(), body.responsibilityEvidenceIds(),
                ImagePublicationBoundary.publicDetails(body.details(), facts, body.details().acceptanceCriteria()), body.knowledge());
    }

    public void requireTextOnly(AgentRun run) {
        requireTextOnly(List.of(run));
    }

    /** 한 목록의 출처를 모아 검사해 티켓마다 별도 조회하지 않는다. */
    public void requireTextOnly(Collection<AgentRun> runs) {
        var checks = new ArrayList<ImageInputProvenanceGuard.SnapshotCheck>();
        for (AgentRun run : runs) {
            var input = inspectDirectInput(run);
            if (input != null) checks.add(new ImageInputProvenanceGuard.SnapshotCheck(input, run.getInquiry().getId()));
        }
        if (!checks.isEmpty() && !imageProvenance.areRetrySafe(checks)) throw unavailable();
    }

    private @Nullable JsonNode inspectDirectInput(AgentRun run) {
        JsonNode input = read(run.getInputSnapshot());
        if (!input.isObject()) throw unavailable();
        if ("CONFIRMED_IMAGE_V1".equals(input.path("publicationPolicy").asString())
                || input.path("imageObservationContext").isArray() && !input.path("imageObservationContext").isEmpty()) throw unavailable();
        JsonNode messages = input.path("messages");
        boolean hasAiInput = false;
        if (!messages.isMissingNode()) {
            if (!messages.isArray()) throw unavailable();
            for (JsonNode message : messages) {
                if (!message.isObject()) throw unavailable();
                JsonNode images = message.path("imageAttachments");
                if (!images.isMissingNode() && (!images.isArray() || !images.isEmpty())) throw unavailable();
                hasAiInput |= "AI".equals(message.path("sender").asString(""));
            }
        }
        if (run.getResult() != null) {
            JsonNode result = read(run.getResult());
            if (!result.isObject()) throw unavailable();
            JsonNode observations = result.path("imageObservations");
            if (!observations.isMissingNode() && (!observations.isArray() || !observations.isEmpty())) throw unavailable();
        }
        return hasAiInput ? input : null;
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json);
        } catch (JacksonException exception) {
            throw unavailable();
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "이미지 분석 정보의 공개 범위를 확인할 수 없습니다.");
    }
}
