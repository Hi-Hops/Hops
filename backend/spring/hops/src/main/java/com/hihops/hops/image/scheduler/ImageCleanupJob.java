package com.hihops.hops.image.scheduler;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.service.ImageMaintenanceService;

import lombok.RequiredArgsConstructor;

/** 주기 실행만 담당한다. 커서·실패·DB 기록은 정리 서비스가 관리한다. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = {"enabled", "cleanup-enabled"}, havingValue = "true")
class ImageCleanupJob {
    private final ImageMaintenanceService maintenance;

    @Scheduled(scheduler = "imageAttachmentCleanupScheduler", fixedDelayString = "${hops.image-attachments.cleanup-delay:PT1M}",
            initialDelayString = "${hops.image-attachments.cleanup-delay:PT1M}")
    void run() { maintenance.runBatch(); }
}
