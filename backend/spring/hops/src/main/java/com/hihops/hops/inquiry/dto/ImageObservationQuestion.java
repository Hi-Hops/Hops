package com.hihops.hops.inquiry.dto;
import java.util.UUID;

/** 문의자에게 현재 확인 가능한 이미지 관찰 질문. */
public record ImageObservationQuestion(UUID observationId, int observationRevision, UUID attachmentId, UUID problemId,
        String text, String state) { }
