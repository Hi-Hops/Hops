package com.hihops.hops.inquiry.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;
import com.hihops.hops.inquiry.repository.ImageStorageGrantRepository;

class ImageStorageGrantAccessTest {
    private final Instant now = Instant.parse("2026-11-23T00:00:00Z");
    private final String key = "chat-attachments/" + UUID.randomUUID();
    private final String hash = "00".repeat(32);

    @Test
    void PUT은_저장전_가림을_거친_동일한_바이트의_예약만_허용한다() {
        var command = new ImageStorageGrantCommand("hops-image-storage-1", ImageStorageGrantCommand.Operation.PUT,
                key, "image/png", 3L, hash, Base64.getEncoder().encodeToString(new byte[32]), "*", null, null);
        ImageStorageGrantAccess.requireAllowed(command, stored("PENDING", null, hash, 3, true, true, "tesseract-local-v1"), now);
        for (var denied : List.of(
                stored("READY", null, hash, 3, true, true, "tesseract-local-v1"),
                stored("PENDING", null, hash, 4, true, true, "tesseract-local-v1"),
                stored("PENDING", null, "11".repeat(32), 3, true, true, "tesseract-local-v1"),
                stored("PENDING", null, hash, 3, true, true, null),
                stored("PENDING", null, hash, 3, false, true, "tesseract-local-v1"))) {
            denied(command, denied);
        }
    }

    @Test
    void GET은_현재_문의자와_출처_및_유효한_보호증명을_검사한다() {
        var command = command(ImageStorageGrantCommand.Operation.GET);
        ImageStorageGrantAccess.requireAllowed(command, stored("BOUND", UUID.randomUUID(), hash, 3, true, true, "tesseract-local-v1"), now);
        ImageStorageGrantAccess.requireAllowed(command, stored("READY", null, hash, 3, true, true, "tesseract-local-v1"), now);
        for (var denied : List.of(
                stored("BOUND", UUID.randomUUID(), hash, 3, true, false, "tesseract-local-v1"),
                stored("BOUND", UUID.randomUUID(), hash, 3, false, true, "tesseract-local-v1"),
                stored("EXPIRED", null, hash, 3, true, true, "tesseract-local-v1"),
                stored("BOUND", UUID.randomUUID(), hash, 3, true, true, null))) {
            denied(command, denied);
        }
        denied(command, new ImageStorageGrantRepository.Stored("READY", null, hash, 3, true, now, true, true));
    }

    @Test
    void 정리는_소유자_탈퇴후에도_미결합_만료_객체만_허용한다() {
        for (var operation : List.of(ImageStorageGrantCommand.Operation.LIST_VERSIONS, ImageStorageGrantCommand.Operation.DELETE_VERSION)) {
            var command = command(operation);
            ImageStorageGrantAccess.requireAllowed(command, stored("EXPIRED", null, hash, 3, false, false, null), now);
            denied(command, stored("BOUND", UUID.randomUUID(), hash, 3, true, true, "tesseract-local-v1"));
            denied(command, stored("PENDING", null, hash, 3, true, true, "tesseract-local-v1"));
        }
    }

    private ImageStorageGrantRepository.Stored stored(String state, UUID message, String digest, long size, boolean active, boolean current, String guard) {
        return new ImageStorageGrantRepository.Stored(state, message, digest, size,
                "tesseract-local-v1".equals(guard), now.plusSeconds(30), active, current);
    }

    private ImageStorageGrantCommand command(ImageStorageGrantCommand.Operation operation) {
        return new ImageStorageGrantCommand("hops-image-storage-1", operation, key, null, null, null, null, null, null,
                operation == ImageStorageGrantCommand.Operation.DELETE_VERSION ? "v1" : null);
    }

    private void denied(ImageStorageGrantCommand command, ImageStorageGrantRepository.Stored stored) {
        assertThatThrownBy(() -> ImageStorageGrantAccess.requireAllowed(command, stored, now))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}
