package com.hihops.hops.inquiry.service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.dto.ImageObservationQuestion;
import com.hihops.hops.inquiry.privacy.SensitiveTextMasker;
import com.hihops.hops.inquiry.repository.ImageObservationRepository;

import lombok.RequiredArgsConstructor;

/** 문의자 이력에서 현재 확인 가능한 관찰만 페이지 단위로 읽는다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class ImageObservationHistoryReader {
    private final ImageObservationRepository observationRepository;

    public Map<UUID, List<ImageObservationQuestion>> forMessages(UUID actorId, UUID inquiryId, Collection<Message> messages,
            Map<UUID, GuideVisibility.GuideView> views) {
        if (messages.isEmpty()) return Map.of();
        Map<UUID, Message> allowed = messages.stream().filter(message -> views.containsKey(message.getId())
                && !views.get(message.getId()).hidden()).collect(Collectors.toMap(Message::getId, message -> message));
        if (allowed.isEmpty()) return Map.of();
        return observationRepository.visible(actorId, inquiryId, allowed.keySet()).stream().collect(Collectors.groupingBy(
                ImageObservationRepository.VisibleObservation::answerId,
                Collectors.mapping(row -> new ImageObservationQuestion(row.id(), row.revision(), row.attachmentId(),
                        row.problemId(), SensitiveTextMasker.mask(row.text()), row.state()), Collectors.toList())));

    }

}
