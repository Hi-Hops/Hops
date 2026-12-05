package com.hihops.hops.inquiry.service;

import java.time.Duration;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.service.port.ImageUsagePolicy;
import com.hihops.hops.inquiry.config.InquiryImageProperties;
import com.hihops.hops.inquiry.repository.AttachmentBindingRepository;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class InquiryImageUsagePolicy implements ImageUsagePolicy {
    private final InquiryImageProperties properties;
    private final AttachmentBindingRepository bindings;

    @Override
    public ImagePurpose purpose() {
        return ImagePurpose.INQUIRY_ATTACHMENT;
    }

    @Override
    public void onReserved(UUID imageId) {
        bindings.register(imageId);
    }

    @Override
    public Duration unboundTtl() {
        return properties.readyTtl();
    }
}
