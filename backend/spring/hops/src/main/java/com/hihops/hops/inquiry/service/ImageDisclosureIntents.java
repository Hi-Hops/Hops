package com.hihops.hops.inquiry.service;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.repository.ImageDisclosureIntentRepository;

import lombok.RequiredArgsConstructor;

/** 전송 때 확인한 공개 의사를 현재 단일 문제에만 적용한다. 복합 문의는 문의자가 다시 고른다. */
@Component
@RequiredArgsConstructor
public class ImageDisclosureIntents {
    private final ImageDisclosureIntentRepository intents;
    private final ImageProblemLinks links;

    @Transactional(propagation = Propagation.MANDATORY)
    public void remember(UUID owner, UUID message, UUID operation, @Nullable List<UUID> attachments,
            @Nullable List<UUID> disclosed) {
        if (disclosed == null || disclosed.isEmpty()) return;
        if (disclosed.size() > 5 || disclosed.stream().anyMatch(Objects::isNull)
                || new HashSet<>(disclosed).size() != disclosed.size()
                || attachments == null || !attachments.containsAll(disclosed)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "공개할 이미지는 이번 메시지의 첨부에서 선택해 주세요.");
        }
        for (UUID attachment : disclosed) {
            int inserted = intents.remember(owner, message, operation, attachment);
            if (inserted != 1) throw new BusinessException(ErrorCode.INVALID_STATE);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(UUID inquiry, UUID owner) {
        var pending = intents.lockPending(inquiry, owner);
        if (pending.isEmpty()) return;
        var problems = intents.problems(inquiry);
        for (var intent : pending) {
            // 복수 문제·정정·수동 변경 뒤에는 전송 때의 의사로 공개 대상을 추정하지 않는다.
            if (problems.size() == 1 && intent.sourceRevision() == intent.currentRevision() && intent.linkRevision() == 0) {
                var source = links.requireOwned(owner, inquiry, intent.attachment(), true);
                links.replace(owner, inquiry, intent.attachment(), intent.operation(), source, 0, problems);
            }
            intents.finish(intent.attachment());
        }
    }

}
