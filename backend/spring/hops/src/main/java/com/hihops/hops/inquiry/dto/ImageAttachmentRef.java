package com.hihops.hops.inquiry.dto;

import java.util.UUID;

/** 이미지 목록 응답에는 내용이나 저장소 주소를 포함하지 않는다. */
public record ImageAttachmentRef(UUID id, String mediaType, int byteSize) { }
