package com.hihops.hops.image.service;

import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.repository.ImageLifecycleRepository;

import lombok.RequiredArgsConstructor;

/** 한 번에 첨부 하나의 S3 버전 목록 한 페이지를 정리한다. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageSweepService {
    private static final Logger log = LoggerFactory.getLogger(ImageSweepService.class);

    public record Cursor(@Nullable UUID after, @Nullable UUID current, @Nullable ImageVersionCursor versions) { }
    public record Step(@Nullable Cursor next, boolean cycleFinished, boolean failed) { }

    private final ImageLifecycleRepository attachments;
    private final ImageCleanupService cleanup;

    public Step sweepNext(@Nullable Cursor cursor) {
        UUID after = cursor == null ? null : cursor.after();
        UUID id = cursor == null ? null : cursor.current();
        ImageVersionCursor versions = cursor == null ? null : cursor.versions();
        if (id == null) {
            var next = attachments.nextExpired(after);
            if (next.isEmpty()) return new Step(null, true, false);
            id = next.get();
        }
        try {
            var page = cleanup.deleteVersionPage(id, versions);
            if (page.next() != null) {
                if (page.next().equals(versions)) {
                    log.warn("첨부 정리 페이지가 진행되지 않아 다음 순회에서 재시도합니다");
                    return new Step(new Cursor(id, null, null), false, true);
                }
                return new Step(new Cursor(after, id, page.next()), false, false);
            }
            return new Step(new Cursor(id, null, null), false, false);
        } catch (ImageStorageException e) {
            log.warn("첨부 객체 정리 실패: 다음 순회에서 재시도합니다");
            return new Step(new Cursor(id, null, null), false, true);
        }
    }
}
