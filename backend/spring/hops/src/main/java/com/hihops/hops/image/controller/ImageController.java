package com.hihops.hops.image.controller;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.hihops.hops.image.dto.ImageMetadata;
import com.hihops.hops.image.service.ImageAssetQueryService;

import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
@RequestMapping("/images")
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
class ImageController {
    private final ImageAssetQueryService queries;

    @GetMapping("/{imageId}")
    ImageMetadata metadata(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID imageId) {
        return queries.findOwned(UUID.fromString(jwt.getSubject()), imageId);
    }
}
