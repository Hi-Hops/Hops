package com.hihops.hops.inquiry.privacy;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.processing.ImageNormalizer;
import com.hihops.hops.image.processing.ImageRedactor;
import com.hihops.hops.image.processing.ocr.OcrTsvParser;
import com.hihops.hops.image.service.port.OcrEngine;

/** 저장 전 정규화·OCR·탐지·가림을 조율한다. 모든 개인정보의 부재를 보증하지 않는다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class ImagePrivacyProtector {
    public static final String VERSION = "tesseract-local-v1";
    private final OcrEngine ocr;
    private final Semaphore slots;

    @Autowired
    public ImagePrivacyProtector(OcrEngine ocr, ImageProcessingProperties properties) {
        this.ocr = ocr;
        this.slots = new Semaphore(properties.processingConcurrency());
    }

    ImagePrivacyProtector(OcrEngine ocr) {
        this(ocr, new ImageProcessingProperties(2, Duration.ofSeconds(15)));
    }

    public byte[] protect(byte[] input) {
        if (!slots.tryAcquire()) throw new ImageProcessingException(ImageProcessingException.Reason.BUSY);
        try {
            // 원본은 한 번만 디코딩하고 같은 불투명 화면을 OCR과 가림에 사용한다.
            BufferedImage image;
            byte[] opaque;
            try {
                image = ImageRedactor.opaque(ImageNormalizer.decode(input));
                opaque = ImageNormalizer.encode(image);
            } catch (IOException invalidImage) {
                throw new IllegalArgumentException("이미지를 처리할 수 없습니다");
            }
            byte[] tsv = recognize(opaque);
            try {
                var lines = OcrTsvParser.parse(tsv, image.getWidth(), image.getHeight());
                var regions = SensitiveImageRegionDetector.detect(lines, image.getWidth(), image.getHeight());
                ImageRedactor.redact(image, regions);
                return ImageNormalizer.encode(image);
            } catch (IOException | RuntimeException invalidOutput) {
                throw new ImageProcessingException(ImageProcessingException.Reason.INVALID_OCR_OUTPUT);
            }
        } finally { slots.release(); }
    }

    private byte[] recognize(byte[] image) {
        try {
            return ocr.read(image);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ImageProcessingException(ImageProcessingException.Reason.INTERRUPTED);
        } catch (TimeoutException timeout) {
            throw new ImageProcessingException(ImageProcessingException.Reason.TIMEOUT);
        } catch (ImageProcessingException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new ImageProcessingException(ImageProcessingException.Reason.OCR_FAILED);
        }
    }
}
