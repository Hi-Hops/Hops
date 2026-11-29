package com.hihops.hops.image.controller;

import java.io.IOException;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.global.idempotency.CommandReceipt;
import com.hihops.hops.global.idempotency.IdempotentRequest;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.dto.ImageUploadCommand;
import com.hihops.hops.image.service.ImageAssetService;

import jakarta.servlet.http.HttpServletRequest;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/image-attachments")
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
class ImageUploadController {
    private static final int MAX_REQUEST_BYTES = 7 * 1024 * 1024;
    private final ImageAssetService service;
    private final JsonMapper mapper;

    ImageUploadController(ImageAssetService service, JsonMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CommandReceipt> upload(@AuthenticationPrincipal Jwt jwt, HttpServletRequest http,
            @RequestHeader(value = IdempotentRequest.HEADER, required = false) @Nullable String key) throws IOException {
        if (http.getContentLengthLong() > MAX_REQUEST_BYTES) throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE);
        byte[] body = http.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE);
        ImageUploadCommand command;
        try {
            command = mapper.readValue(body, ImageUploadCommand.class);
        } catch (JacksonException e) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        if (command == null) throw new BusinessException(ErrorCode.INVALID_INPUT);
        IdempotentRequest request = IdempotentRequest.of(jwt, http, key, command.requestId(), "");
        return service.upload(ImagePurpose.INQUIRY_ATTACHMENT, request, command.mediaType(), command.dataBase64()).toResponseEntity();
    }

}
