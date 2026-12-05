package com.hihops.hops.image.dto;

import org.jspecify.annotations.Nullable;

/** 버전 목록의 다음 페이지 기준. 저장소 구현과 발급 계약에서 공유한다. */
public record ImageVersionCursor(@Nullable String keyMarker, @Nullable String versionIdMarker) { }
