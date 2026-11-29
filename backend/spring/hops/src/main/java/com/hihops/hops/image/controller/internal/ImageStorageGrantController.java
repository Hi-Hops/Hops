package com.hihops.hops.image.controller.internal;

import java.io.IOException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.dto.ImageStorageGrant;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;
import com.hihops.hops.image.service.ImageStorageGrantService;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 전용 서비스 인증을 거친 요청만 수신한다. 브라우저·AI·사용자 JWT에는 발급하지 않는다. */
@Hidden
@RestController
@RequestMapping("/internal/v2/image-storage/grants")
@ConditionalOnProperty(prefix = "hops.image-attachments.issuer", name = "enabled", havingValue = "true")
public class ImageStorageGrantController {
    private static final int MAX_REQUEST_BYTES = 16 * 1024;
    private final ImageStorageGrantService service;
    private final JsonMapper mapper;

    public ImageStorageGrantController(ImageStorageGrantService service, JsonMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ImageStorageGrant> issue(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE);
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE);
        ImageStorageGrantCommand command;
        try {
            command = mapper.readerFor(ImageStorageGrantCommand.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(body);
        } catch (JacksonException exception) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        if (command == null) throw new BusinessException(ErrorCode.INVALID_INPUT);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.issue(command));
    }
}
