package com.hihops.hops.image.service;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.image.repository.ImageLifecycleRepository;
import com.hihops.hops.image.service.ImageSweepService.Cursor;

import lombok.RequiredArgsConstructor;

/** 명시적으로 활성화한 환경에서만 미사용 이미지를 만료시키고 한 번에 최대 10페이지를 정리한다. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = {"enabled", "cleanup-enabled"}, havingValue = "true")
public class ImageMaintenanceService {
    static final int MAX_STEPS = 10;
    private final ImageExpiryService expiry;
    private final ImageSweepService sweep;
    private final ImageLifecycleRepository attachments;
    private @Nullable Cursor cursor;

    public void runBatch() {
        expiry.expireBatch();
        for (int step = 0; step < MAX_STEPS; step++) {
            var result = sweep.sweepNext(cursor);
            cursor = result.next();
            if (result.cycleFinished()) return;
            if (!result.failed() && cursor != null && cursor.current() == null) {
                attachments.markCleaned(cursor.after());
            }
        }
    }
}
