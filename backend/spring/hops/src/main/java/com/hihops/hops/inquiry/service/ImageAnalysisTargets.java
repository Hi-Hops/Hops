package com.hihops.hops.inquiry.service;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.repository.ImageAnalysisTargetRepository;
import com.hihops.hops.inquiry.repository.ImageAnalysisTargetRepository.AttachmentVersion;
import com.hihops.hops.inquiry.repository.ImageAnalysisTargetRepository.SelectedVersion;
import com.hihops.hops.inquiry.repository.ImageAnalysisTargetRepository.Version;

import lombok.RequiredArgsConstructor;

/** 이미지의 분석 대상만 관리하며 담당자 공개 관계는 변경하지 않는다. */
@Component
@RequiredArgsConstructor
public class ImageAnalysisTargets {
    private final ImageAnalysisTargetRepository targets;

    /** 호출자는 문의 행을 잠그고 요청자의 멱등 명령을 접수한 뒤 같은 거래에서 호출한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void replace(UUID actorId, UUID inquiryId, UUID attachmentId, UUID operationId,
            int expectedRevision, List<UUID> problemIds) {
        if (problemIds == null || problemIds.size() > 100 || problemIds.stream().anyMatch(Objects::isNull)
                || new HashSet<>(problemIds).size() != problemIds.size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        var rows = targets.lockVersion(actorId, inquiryId, attachmentId);
        Version version = rows.stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (version.analysis() != expectedRevision) throw new BusinessException(ErrorCode.ATTACHMENT_ANALYSIS_VERSION_CONFLICT);
        if (!problemIds.isEmpty()) {
            var known = targets.knownProblems(inquiryId, problemIds);
            if (!new HashSet<>(known).equals(new HashSet<>(problemIds))) throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        int next = Math.incrementExact(version.analysis());
        targets.history(attachmentId, next, actorId, operationId, version.message(), "USER_SELECTED", problemIds);
        int changed = targets.replace(attachmentId, next, version.message(), version.analysis(), problemIds);
        if (changed != 1) throw new BusinessException(ErrorCode.ATTACHMENT_ANALYSIS_VERSION_CONFLICT);
    }

    /** 메시지가 바뀌면 이전 분석 대상은 다시 선택할 때까지 사용하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void invalidateForRevision(UUID actorId, UUID messageId, int messageRevision, UUID operationId) {
        var rows = targets.lockRevisable(actorId, messageId);
        if (rows.isEmpty()) return;
        var ids = rows.stream().map(AttachmentVersion::id).toList();
        for (var row : rows) {
            targets.history(row.id(), Math.incrementExact(row.revision()), actorId, operationId,
                    messageRevision, "MESSAGE_REVISED", List.of());
        }
        targets.invalidate(ids);
    }

    /** 재분석은 한 이미지와 명시적으로 선택된 하나의 문제만 대상으로 한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Selected requireSingle(UUID actorId, UUID inquiryId, UUID attachmentId, int expectedRevision) {
        var versions = targets.lockSelected(actorId, inquiryId, attachmentId);
        SelectedVersion version = versions.stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (version.revision() != expectedRevision) throw new BusinessException(ErrorCode.ATTACHMENT_ANALYSIS_VERSION_CONFLICT);
        var rows = targets.targets(attachmentId);
        if (rows.size() != 1 || !rows.getFirst().valid()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "분석할 문제 하나를 다시 선택해 주세요.");
        }
        return new Selected(version.messageId(), rows.getFirst().problemId());
    }

    public record Selected(UUID messageId, UUID problemId) { }
}
