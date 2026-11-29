package com.hihops.hops.image.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.global.idempotency.CommandResult;
import com.hihops.hops.global.idempotency.IdempotencyService;
import com.hihops.hops.global.idempotency.IdempotentRequest;
import com.hihops.hops.global.idempotency.OperationState;
import com.hihops.hops.global.idempotency.ResourceRef;
import com.hihops.hops.global.idempotency.ResourceType;
import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.domain.ProcessedImage;
import com.hihops.hops.image.processing.PngBase64Decoder;
import com.hihops.hops.image.repository.ImageAssetRepository;
import com.hihops.hops.image.service.port.ImageObjectStore;
import com.hihops.hops.image.service.port.ImageUsagePolicy;

@Service
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImageAssetService {
    private static final Logger log = LoggerFactory.getLogger(ImageAssetService.class);
    private final IdempotencyService idempotency;
    private final ImageObjectStore store;
    private final ImageAssetRepository images;
    private final Clock clock;
    private final ImageProcessingService processor;
    private final EnumMap<ImagePurpose, ImageUsagePolicy> usages = new EnumMap<>(ImagePurpose.class);
    private final Semaphore slots;

    public ImageAssetService(IdempotencyService idempotency, ImageObjectStore store, ImageAssetRepository images,
            ImageProcessingProperties properties, Clock clock, ImageProcessingService processor,
            List<ImageUsagePolicy> policies) {
        this.idempotency = idempotency;
        this.store = store;
        this.images = images;
        this.clock = clock;
        this.processor = processor;
        for (var policy : policies) {
            Duration ttl = policy.unboundTtl();
            if (policy.purpose() == null || ttl == null || ttl.isNegative() || ttl.isZero()
                    || usages.putIfAbsent(policy.purpose(), policy) != null) {
                throw new IllegalStateException("이미지 용도별 보관 정책이 올바르지 않습니다");
            }
        }
        this.slots = new Semaphore(properties.processingConcurrency());
    }

    public CommandResult upload(ImagePurpose purpose, IdempotentRequest request, String mediaType, String encoded) {
        ImageUsagePolicy usage = usages.get(purpose);
        if (usage == null) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        byte[] input;
        try {
            input = PngBase64Decoder.decode(mediaType, encoded);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        String inputDigest = digest(input);
        // 기존 입력 해시를 유지한다. 저장 원장의 용도도 대조한 뒤 완료 영수증을 재전달한다.
        IdempotentRequest hashedRequest = new IdempotentRequest(request.actorId(), request.requestId(),
                request.httpMethod(), request.requestPath(), new UploadIdentity(mediaType, inputDigest));
        var previous = idempotency.replayIfPresent(hashedRequest);
        if (previous.isPresent()) {
            requirePurpose(previous.get(), request.actorId(), purpose);
            if (previous.get().receipt().state() != OperationState.PENDING) return previous.get();
        }

        if (!slots.tryAcquire()) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        try {
            ProcessedImage processed;
            try {
                processed = processor.process(purpose, input);
            } catch (IllegalArgumentException invalid) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            } catch (ImageProcessingException failure) {
                log.warn("이미지 보호 처리 실패 reason={}", failure.reason());
                throw new BusinessException(failure.reason() == ImageProcessingException.Reason.BUSY
                        ? ErrorCode.TOO_MANY_REQUESTS : ErrorCode.SERVICE_UNAVAILABLE,
                        "이미지 가드레일을 완료하지 못했습니다.");
            }
            byte[] clean = processed.content();
            String contentDigest = digest(clean);
            CommandResult reservation = idempotency.reserve(hashedRequest, operationId -> {
                UUID imageId = UUID.randomUUID();
                images.reserve(imageId, request.actorId(), operationId, purpose, inputDigest,
                        contentDigest, clean.length, processed.policyVersion());
                usage.onReserved(imageId);
                return new ResourceRef(ResourceType.IMAGE_ATTACHMENT, imageId);
            });
            requirePurpose(reservation, request.actorId(), purpose);
            if (reservation.receipt().state() != OperationState.PENDING) return reservation;
            ResourceRef resource = reservation.receipt().resource();
            if (resource == null || resource.type() != ResourceType.IMAGE_ATTACHMENT) {
                throw new IllegalStateException("이미지 접수 대상이 올바르지 않습니다");
            }
            UUID leaseToken = UUID.randomUUID();
            if (!images.acquireUpload(resource.id(), request.actorId(), reservation.receipt().operationId(), leaseToken)) {
                return idempotency.replayIfPresent(hashedRequest).orElse(reservation);
            }
            try {
                ImageObjectStore.SaveResult result;
                try {
                    result = store.putOrVerify(resource.id(), clean);
                } catch (ImageStorageException failure) {
                    log.warn("이미지 저장 연결 실패 operationId={}", reservation.receipt().operationId());
                    return reservation;
                }
                if (result != ImageObjectStore.SaveResult.STORED) {
                    log.warn("이미지 저장 결과 미확정 operationId={} result={}", reservation.receipt().operationId(), result);
                    return reservation;
                }
                return idempotency.completeReserved(hashedRequest, reservation.receipt().operationId(), () -> {
                    if (!images.markReady(resource.id(), request.actorId(), reservation.receipt().operationId(), purpose,
                            inputDigest, contentDigest, clean.length, clock.instant().plus(usage.unboundTtl()), leaseToken)) {
                        throw new IllegalStateException("이미지 상태를 확정할 수 없습니다");
                    }
                });
            } finally {
                images.finishUpload(resource.id(), leaseToken);
            }
        } finally { slots.release(); }
    }

    private void requirePurpose(CommandResult result, UUID ownerId, ImagePurpose purpose) {
        var resource = result.receipt().resource();
        if (resource != null && resource.type() == ResourceType.IMAGE_ATTACHMENT
                && !images.owned(ownerId, resource.id(), purpose)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", e);
        }
    }

    private record UploadIdentity(String mediaType, String inputSha256) { }

}
