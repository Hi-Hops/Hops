package com.hihops.hops.inquiry.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.service.ImageBindingService;
import com.hihops.hops.inquiry.repository.AttachmentBindingRepository;

class AttachmentBindingServiceTest {
    @Test
    void 기능_플래그가_꺼져_있으면_첨부를_연결하지_않는다() {
        AttachmentBindingRepository jdbc = mock(AttachmentBindingRepository.class);
        var service = new AttachmentBindingService(jdbc, mock(ImageBindingService.class), false);
        assertThatThrownBy(() -> service.bind(UUID.randomUUID(), UUID.randomUUID(), List.of(UUID.randomUUID())))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.errorCode())
                                .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
        verifyNoInteractions(jdbc);
    }
}
