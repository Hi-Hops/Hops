package com.hihops.hops.inquiry.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;
import com.hihops.hops.image.service.port.ImageStorageGrantAuthorizer;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;
import com.hihops.hops.inquiry.repository.ImageStorageGrantRepository;
import com.hihops.hops.inquiry.repository.ImageStorageGrantRepository.Stored;

/** 서비스 토큰만으로 임의 객체를 서명하지 않고 Spring의 가림 증명·현재 저장 상태를 확인한다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments.issuer", name = "enabled", havingValue = "true")
public class ImageStorageGrantAccess implements ImageStorageGrantAuthorizer {
    private final ImageStorageGrantRepository attachments;
    private final Clock clock;

    public ImageStorageGrantAccess(ImageStorageGrantRepository attachments, Clock clock) {
        this.attachments = attachments;
        this.clock = clock;
    }

    public void requireAllowed(ImageStorageGrantCommand command) {
        UUID id = command.validate();
        var stored = attachments.find(id).orElseThrow(ImageStorageGrantAccess::unavailable);
        requireAllowed(command, stored, clock.instant());
    }

    // DB 조회와 같은 조건을 단위 검증할 수 있도록 저장 snapshot에 대한 순수 판정을 분리한다.
    static void requireAllowed(ImageStorageGrantCommand command, Stored stored, Instant now) {
        boolean cleanup = command.operation() == ImageStorageGrantCommand.Operation.LIST_VERSIONS
                || command.operation() == ImageStorageGrantCommand.Operation.DELETE_VERSION;
        if (cleanup) {
            if (!"EXPIRED".equals(stored.state()) || stored.messageId() != null) throw unavailable();
            return;
        }
        if (!stored.ownerActive() || !ImagePrivacyProtector.VERSION.equals(stored.guardVersion())) throw unavailable();
        if (command.operation() == ImageStorageGrantCommand.Operation.PUT) {
            if (!"PENDING".equals(stored.state()) || stored.messageId() != null
                    || stored.size() != command.contentLength() || !stored.digest().equals(command.contentSha256())) throw unavailable();
            return;
        }
        boolean readable = switch (stored.state()) {
            case "PENDING" -> stored.messageId() == null;
            case "READY" -> stored.messageId() == null && stored.expiresAt() != null && now.isBefore(stored.expiresAt());
            case "BOUND" -> stored.messageId() != null && stored.sourceCurrent();
            default -> false;
        };
        if (!readable) throw unavailable();
    }

    private static BusinessException unavailable() { return new BusinessException(ErrorCode.NOT_FOUND); }
}
