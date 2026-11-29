package com.hihops.hops.image.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.service.port.ImageObjectStore;

class VerifiedImageReaderTest {
    private final ImageObjectStore store = mock(ImageObjectStore.class);
    private final VerifiedImageReader reader = new VerifiedImageReader(store);
    private final UUID id = UUID.randomUUID();

    @Test
    void 크기와_해시가_일치한_바이트만_반환한다() {
        byte[] content = {1, 2, 3};
        when(store.get(id)).thenReturn(content);
        assertThat(reader.read(id, content.length, VerifiedImageReader.sha256(content))).isEqualTo(content);
        assertUnavailable(() -> reader.read(id, content.length + 1, VerifiedImageReader.sha256(content)));
        assertUnavailable(() -> reader.read(id, content.length, "00".repeat(32)));
    }

    @Test
    void 저장소_장애의_내부_상세를_응답으로_전달하지_않는다() {
        when(store.get(id)).thenThrow(new ImageStorageException());
        assertUnavailable(() -> reader.read(id, 3, "00".repeat(32)));
    }

    private static void assertUnavailable(ThrowingCallable work) {
        assertThatThrownBy(work).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.errorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
    }
}
