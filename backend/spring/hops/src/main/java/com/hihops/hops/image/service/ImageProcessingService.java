package com.hihops.hops.image.service;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageLimits;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.domain.ProcessedImage;
import com.hihops.hops.image.service.port.ImageProcessingPolicy;

/** 서버 용도의 정책을 실행한다. 미등록 용도에 기본 정책으로 우회하지 않는다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageProcessingService {
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
    private final Map<ImagePurpose, ImageProcessingPolicy> policies;
    private final Semaphore slots;

    public ImageProcessingService(List<ImageProcessingPolicy> policies, ImageProcessingProperties properties) {
        var registered = new EnumMap<ImagePurpose, ImageProcessingPolicy>(ImagePurpose.class);
        for (var policy : policies) {
            if (policy.purpose() == null || policy.version() == null || policy.version().isBlank()
                    || policy.version().length() > 40 || registered.putIfAbsent(policy.purpose(), policy) != null) {
                throw new IllegalStateException("이미지 처리 정책은 용도마다 하나의 유효한 버전으로 등록해야 합니다");
            }
        }
        this.policies = Map.copyOf(registered);
        this.slots = new Semaphore(properties.processingConcurrency());
    }

    public ProcessedImage process(ImagePurpose purpose, byte[] input) {
        Objects.requireNonNull(purpose);
        Objects.requireNonNull(input);
        if (input.length == 0 || input.length > ImageLimits.MAX_INPUT_BYTES) {
            throw new IllegalArgumentException("이미지 파일 크기가 허용 범위를 벗어났습니다");
        }
        var policy = policies.get(purpose);
        if (policy == null) throw new ImageProcessingException(ImageProcessingException.Reason.POLICY_UNAVAILABLE);
        if (!slots.tryAcquire()) throw new ImageProcessingException(ImageProcessingException.Reason.BUSY);
        try {
            byte[] content = policy.process(input.clone());
            if (content == null || content.length < PNG_SIGNATURE.length || content.length > ImageLimits.MAX_OUTPUT_BYTES
                    || !Arrays.equals(PNG_SIGNATURE, Arrays.copyOf(content, PNG_SIGNATURE.length))) {
                throw new ImageProcessingException(ImageProcessingException.Reason.INVALID_POLICY_OUTPUT);
            }
            return new ProcessedImage(purpose, policy.version(), content);
        } finally { slots.release(); }
    }
}
