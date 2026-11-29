package com.hihops.hops.inquiry.controller;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.hihops.hops.inquiry.dto.ImageAttachmentMetadata;
import com.hihops.hops.inquiry.service.ImageAttachmentQueryService;

import lombok.RequiredArgsConstructor;

/** 이미지의 문의 연결·공개·분석 정보를 포함하는 문의자 조회 API. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/image-attachments")
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
class InquiryImageAttachmentController {
    private final ImageAttachmentQueryService queries;

    @GetMapping("/{attachmentId}")
    ImageAttachmentMetadata metadata(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID attachmentId) {
        return queries.findOwned(UUID.fromString(jwt.getSubject()), attachmentId);
    }
}
