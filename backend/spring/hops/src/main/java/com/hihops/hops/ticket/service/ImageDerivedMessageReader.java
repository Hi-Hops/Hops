package com.hihops.hops.ticket.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.ticket.repository.ImageDerivedMessageRepository;

import lombok.RequiredArgsConstructor;

/** 이미지 범위가 승인되기 전에는 그 이미지가 입력된 AI 답변을 담당자·사례에 투영하지 않는다. */
@Component
@RequiredArgsConstructor
class ImageDerivedMessageReader {
    private static final int BATCH_SIZE = 500;
    // 대화가 지나치게 크면 일부만 검사한 뒤 공개하지 않고 요청된 AI 메시지 전체를 숨긴다.
    private static final int MAX_MESSAGES = 5000;
    private static final int MAX_REFERENCES = 50000;
    private static final int MAX_BATCHES = 40;
    private final ImageDerivedMessageRepository images;

    Set<UUID> restricted(Collection<Message> messages) {
        var ids = messages.stream().filter(message -> message.getSenderType() == SenderType.AI)
                .map(Message::getId).collect(Collectors.toSet());
        if (ids.isEmpty()) return Set.of();
        if (ids.size() > MAX_MESSAGES) return Set.copyOf(ids);
        Set<UUID> visited = new HashSet<>(ids);
        Set<UUID> restricted = new HashSet<>();
        Map<UUID, Set<UUID>> children = new HashMap<>();
        Set<UUID> frontier = ids;
        int referenceCount = 0;
        int batchCount = 0;
        while (!frontier.isEmpty()) {
            var ordered = new ArrayList<>(frontier);
            Set<UUID> next = new HashSet<>();
            for (int offset = 0; offset < ordered.size(); offset += BATCH_SIZE) {
                if (++batchCount > MAX_BATCHES) return Set.copyOf(ids);
                var batch = ordered.subList(offset, Math.min(offset + BATCH_SIZE, ordered.size()));
                restricted.addAll(images.directlyRestricted(batch));
                int remaining = MAX_REFERENCES - referenceCount;
                var references = images.references(batch, remaining + 1);
                if (references.size() > remaining) return Set.copyOf(ids);
                referenceCount += references.size();
                for (var reference : references) {
                    if (reference.parent() == null) {
                        restricted.add(reference.child());
                        continue;
                    }
                    children.computeIfAbsent(reference.parent(), ignored -> new HashSet<>()).add(reference.child());
                    if (visited.add(reference.parent())) next.add(reference.parent());
                }
            }
            if (visited.size() > MAX_MESSAGES) return Set.copyOf(ids);
            frontier = next;
        }
        var queue = new ArrayDeque<>(restricted);
        while (!queue.isEmpty()) {
            for (UUID child : children.getOrDefault(queue.removeFirst(), Set.of())) {
                if (restricted.add(child)) queue.addLast(child);
            }
        }
        restricted.retainAll(ids);
        return Set.copyOf(restricted);
    }

}
