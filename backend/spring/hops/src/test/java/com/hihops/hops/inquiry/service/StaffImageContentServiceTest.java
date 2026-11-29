package com.hihops.hops.inquiry.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.service.VerifiedImageReader;
import com.hihops.hops.image.service.port.ImageObjectStore;
import com.hihops.hops.inquiry.repository.StaffImageRepository;

class StaffImageContentServiceTest {
    @Test
    void presigned_저장소_오류도_내용없이_서비스_오류로_반환한다() throws IOException {
        var access = mock(StaffImageAccess.class);
        var store = mock(ImageObjectStore.class);
        var service = new StaffImageContentService(access, new VerifiedImageReader(store));
        var jwt = mock(Jwt.class);
        UUID ticket = UUID.randomUUID();
        UUID image = UUID.randomUUID();
        when(access.readable(jwt, ticket, image)).thenReturn(new StaffImageRepository.ContentRef("00".repeat(32), 3, "revision-1"));
        when(store.get(image)).thenThrow(new ImageStorageException());
        assertThatThrownBy(() -> service.content(jwt, ticket, image)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
    }

    @Test
    void 목록_조회_중_공개_차수가_바뀌면_오래된_결과를_반환하지_않는다() {
        var access = mock(StaffImageAccess.class);
        var service = new StaffImageContentService(access, new VerifiedImageReader(mock(ImageObjectStore.class)));
        var jwt = mock(Jwt.class);
        UUID ticket = UUID.randomUUID();
        UUID image = UUID.randomUUID();
        when(access.list(jwt, ticket)).thenReturn(List.of(new StaffImageRepository.LinkedRef(image, 4, "revision-1")),
                List.of(new StaffImageRepository.LinkedRef(image, 4, "revision-2")));
        assertThatThrownBy(() -> service.list(jwt, ticket)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
    }
}
