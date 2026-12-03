package com.hihops.hops.inquiry.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;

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
    void 목록은_현재_권한을_한번_조회하고_이미지_바이트를_읽지_않는다() {
        var access = mock(StaffImageAccess.class);
        var images = mock(VerifiedImageReader.class);
        var service = new StaffImageContentService(access, images);
        var jwt = mock(Jwt.class);
        UUID ticket = UUID.randomUUID();
        UUID image = UUID.randomUUID();
        when(access.list(jwt, ticket)).thenReturn(List.of(new StaffImageRepository.LinkedRef(image, 4, "revision-1")));
        assertThat(service.list(jwt, ticket)).singleElement().satisfies(ref -> assertThat(ref.id()).isEqualTo(image));
        verify(access, times(1)).list(jwt, ticket);
        verifyNoInteractions(images);
    }

    @Test
    void 내용_조회중_권한이나_출처가_바뀌면_바이트를_반환하지_않는다() {
        var access = mock(StaffImageAccess.class);
        var images = mock(VerifiedImageReader.class);
        var service = new StaffImageContentService(access, images);
        var jwt = mock(Jwt.class);
        UUID ticket = UUID.randomUUID();
        UUID image = UUID.randomUUID();
        String digest = "00".repeat(32);
        when(access.readable(jwt, ticket, image)).thenReturn(
                new StaffImageRepository.ContentRef(digest, 3, "revision-1"),
                new StaffImageRepository.ContentRef(digest, 3, "revision-2"));
        when(images.read(image, 3, digest)).thenReturn(new byte[]{1, 2, 3});
        assertThatThrownBy(() -> service.content(jwt, ticket, image)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}
