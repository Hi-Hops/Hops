package com.hihops.hops.inquiry.domain;

import java.util.UUID;

/** 현재 이미지가 결합된 원문과 공개 관계의 버전. */
public record ImageAttachmentSource(UUID messageId, int messageRevision, int linkRevision) { }
