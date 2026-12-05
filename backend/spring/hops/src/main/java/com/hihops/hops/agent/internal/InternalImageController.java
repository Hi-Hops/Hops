package com.hihops.hops.agent.internal;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.hihops.hops.agent.service.InternalImageContentService;

/** 서비스 인증과 실행의 현재 권한·버전·고정 참조를 검증한 뒤 이미지 바이트를 전달한다. */
@RestController
@RequestMapping("/internal/v2/runs/{runId}/image-attachments")
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
class InternalImageController {
    private final InternalImageContentService service;

    InternalImageController(InternalImageContentService service) { this.service = service; }

    @GetMapping("/{attachmentId}")
    ResponseEntity<byte[]> content(@PathVariable UUID runId, @PathVariable UUID attachmentId,
            @RequestParam int inquiryVersion) {
        byte[] bytes = service.content(runId, inquiryVersion, attachmentId);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(bytes);
    }

}
