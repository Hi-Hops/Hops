package com.hihops.hops.inquiry.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.hihops.hops.image.service.ImageAssetQueryService;
import com.hihops.hops.image.service.ImageAssetService;
import com.hihops.hops.image.service.ImageBindingService;
import com.hihops.hops.image.service.ImageCleanupService;
import com.hihops.hops.image.service.ImageExpiryService;
import com.hihops.hops.image.service.ImageMaintenanceService;
import com.hihops.hops.image.service.ImageStorageGrantService;
import com.hihops.hops.image.service.ImageSweepService;

/** 외부 저장소 구현이나 SQL이 이미지 API·업무 조율 계층으로 다시 들어오는 것을 방지한다. */
class ImageLayerBoundaryTest {
    @Test
    void 이미지_유스케이스는_JDBC와_AWS_SDK를_직접_주입받지_않는다() {
        for (Class<?> type : List.of(ImageAssetService.class, ImageAssetQueryService.class,
                ImageBindingService.class, ImageCommandService.class,
                ImageAttachmentQueryService.class, StaffImageContentService.class, StaffImageAccess.class,
                AttachmentHistoryReader.class, AttachmentBindingService.class, ImageStorageGrantService.class,
                ImageStorageGrantAccess.class, ImageProblemLinks.class, ImageAnalysisTargets.class,
                ImageDisclosureIntents.class, ImageMaintenanceService.class,
                ImageExpiryService.class, ImageCleanupService.class, ImageSweepService.class,
                ImageObservationWriter.class, ImageObservationProblemResolver.class, ImageObservationResponseService.class,
                ImageObservationHistoryReader.class)) {
            assertThat(Arrays.stream(type.getDeclaredFields()).map(field -> field.getType().getPackageName()))
                    .as(type.getSimpleName()).noneMatch(name -> name.startsWith("software.amazon.awssdk")
                            || name.startsWith("org.springframework.jdbc"));
        }
    }

    @Test
    void 컨트롤러와_스케줄러는_이미지_저장소를_직접_주입받지_않는다() throws ClassNotFoundException {
        for (String name : List.of("image.controller.ImageUploadController", "image.controller.ImageController",
                "inquiry.controller.InquiryImageAttachmentController", "inquiry.controller.StaffImageController",
                "inquiry.controller.AttachmentHistoryController", "agent.internal.InternalImageController",
                "image.controller.internal.ImageStorageGrantController", "image.scheduler.ImageCleanupJob")) {
            var type = Class.forName("com.hihops.hops." + name);
            assertThat(Arrays.stream(type.getDeclaredFields()).map(field -> field.getType().getName()))
                    .as(name).noneMatch(field -> field.startsWith("software.amazon.awssdk")
                            || field.startsWith("org.springframework.jdbc") || field.endsWith("ImageObjectStore"));
        }
    }

    @Test
    void AI_입력과_티켓_공개_정책도_JDBC를_직접_주입받지_않는다() throws ClassNotFoundException {
        for (String name : List.of("agent.service.ImageRunReferences", "agent.service.ImageObservationInputs",
                "agent.service.ImageEvidenceValidator", "ticket.service.ImageDerivedMessageReader")) {
            var type = Class.forName("com.hihops.hops." + name);
            assertThat(Arrays.stream(type.getDeclaredFields()).map(field -> field.getType().getPackageName()))
                    .as(name).noneMatch(field -> field.startsWith("org.springframework.jdbc"));
        }
    }
}
