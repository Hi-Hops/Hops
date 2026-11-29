package com.hihops.hops.global.validation;

import java.util.List;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

/** 빈 본문과 첨부 목록을 함께 검증하는 메시지 입력. 첨부의 소유권·준비 상태는 저장 거래에서 검사한다. */
public interface AttachedUserContent {
    String content();
    @Nullable List<UUID> attachmentIds();
}
