package com.hihops.hops.agent.service;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import com.hihops.hops.agent.dto.AiRunRequest.InputImageObservation;
import com.hihops.hops.agent.repository.ImageEvidenceRepository;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 모델이 참조한 저장 관찰을 현재 DB·불변 실행 입력과 대조한다. */
@Component
@RequiredArgsConstructor
public class ImageEvidenceValidator {
    private final ImageEvidenceRepository observations;
    private final JsonMapper mapper;

    public Map<UUID, InputImageObservation> current(JsonNode input) {
        return current(input, null);
    }

    public Map<UUID, InputImageObservation> published(JsonNode input, Set<UUID> ids) {
        var publicInput = input.deepCopy();
        require(publicInput.isObject());
        ((ObjectNode) publicInput).put("kind", "CASE_DRAFT");
        return current(publicInput, ids);
    }

    /** 같은 문구의 재확인은 허용하되, 철회된 관찰을 정본 변경 없이 공개본에서 제외한다. */
    public Set<UUID> stillConfirmed(JsonNode input, UUID problemId, Set<UUID> ids) {
        var allowed = new HashSet<UUID>();
        var values = input.path("imageObservationContext");
        if (values.isMissingNode()) return Set.of();
        require(values.isArray() && values.size() <= 15);
        UUID inquiryId = UUID.fromString(input.path("inquiryId").asString());
        for (var value : values) {
            var item = mapper.treeToValue(value, InputImageObservation.class);
            if (item == null || !ids.contains(item.observationId()) || !problemId.equals(item.problemId())
                    || !"CONFIRMED".equals(item.state())) continue;
            boolean current = observations.stillConfirmed(inquiryId, problemId, item);
            if (current) allowed.add(item.observationId());
        }
        return Set.copyOf(allowed);
    }

    /** 저장 공개본에서 실제 인용한 출처만 검사해 무관한 관찰의 후속 응답과 분리한다. */
    public Map<UUID, InputImageObservation> current(JsonNode input, @Nullable Set<UUID> requiredIds) {
        var values = input.path("imageObservationContext");
        if (values.isMissingNode()) {
            require(requiredIds == null || requiredIds.isEmpty());
            return Map.of();
        }
        require(values.isArray() && values.size() <= 15);
        var found = new LinkedHashMap<UUID, InputImageObservation>();
        UUID inquiry = UUID.fromString(input.path("inquiryId").asString());
        boolean staff = "CASE_DRAFT".equals(input.path("kind").asString());
        for (JsonNode value : values) {
            var item = mapper.treeToValue(value, InputImageObservation.class);
            if (requiredIds != null && item != null && !requiredIds.contains(item.observationId())) continue;
            require(item != null && item.observationRevision() > 0 && item.messageRevision() > 0
                    && item.text() != null && !item.text().isBlank()
                    && found.putIfAbsent(item.observationId(), item) == null);
            boolean valid = observations.matches(inquiry, item, staff);
            require(valid);
        }
        require(requiredIds == null || found.keySet().equals(requiredIds));
        return Map.copyOf(found);
    }

    public Map<UUID, String> confirmedSources(JsonNode input, String problemRef) {
        var allowed = new LinkedHashMap<UUID, String>();
        for (var item : current(input).values()) {
            if (item.problemId().toString().equals(problemRef) && "CONFIRMED".equals(item.state())) {
                allowed.put(item.observationId(), item.text());
            }
        }
        return Map.copyOf(allowed);
    }

    private static void require(boolean valid) {
        if (!valid) throw new AgentResultRejectedException("INVALID_OUTPUT", "현재 이미지 관찰 출처를 확인할 수 없습니다");
    }
}
