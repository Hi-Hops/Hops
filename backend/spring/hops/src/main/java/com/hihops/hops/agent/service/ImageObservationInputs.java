package com.hihops.hops.agent.service;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.hihops.hops.agent.dto.AiRunRequest.InputImageObservation;
import com.hihops.hops.agent.dto.AiRunRequest.InputMessage;
import com.hihops.hops.agent.repository.ImageObservationInputRepository;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.privacy.SensitiveTextMasker;

import lombok.RequiredArgsConstructor;

/** 현재 저장 출처만 실행 입력으로 투영한다. CASE에는 현재 공개된 확인 관찰만 제공한다. */
@Component
@RequiredArgsConstructor
public class ImageObservationInputs {
    private final ImageObservationInputRepository observations;

    /** 삭제·정정 후에도 이미지 영향을 받은 문의의 공개 경계를 되돌리지 않는다. */
    public boolean requiresPublication(UUID inquiryId, UUID ownerId) {
        return observations.requiresPublication(inquiryId, ownerId);
    }

    public List<InputImageObservation> owned(UUID inquiryId, UUID ownerId, List<UUID> problemIds,
            List<InputMessage> messages) {
        if (problemIds.isEmpty() || messages.isEmpty()) return List.of();
        Set<UUID> sourceIds = messages.stream().map(InputMessage::id).collect(Collectors.toSet());
        return read(inquiryId, ownerId, problemIds, false).stream().filter(item -> sourceIds.contains(item.messageId())).toList();
    }

    public List<InputImageObservation> disclosed(UUID inquiryId, UUID ownerId, UUID problemId) {
        return read(inquiryId, ownerId, List.of(problemId), true);
    }

    private List<InputImageObservation> read(UUID inquiryId, UUID ownerId, List<UUID> problems, boolean staff) {
        var result = observations.current(inquiryId, ownerId, problems, staff);
        if (result.size() > 15 || result.stream().anyMatch(item ->
                !SensitiveTextMasker.mask(item.text()).equals(item.text()))) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "이미지 관찰의 입력 범위를 확인할 수 없습니다.");
        }
        return result;
    }
}
