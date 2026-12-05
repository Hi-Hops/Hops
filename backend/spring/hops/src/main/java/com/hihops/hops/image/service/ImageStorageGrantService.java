package com.hihops.hops.image.service;

import java.util.concurrent.Semaphore;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageStorageGrant;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;
import com.hihops.hops.image.service.port.ImageStorageGrantAuthorizer;
import com.hihops.hops.image.service.port.ImageStorageSigner;

/** 발급 명령의 입력·업무 권한·동시 실행을 검사한 뒤 서명 어댑터에 위임한다. */
@Service
@ConditionalOnProperty(prefix = "hops.image-attachments.issuer", name = "enabled", havingValue = "true")
public class ImageStorageGrantService {
    private final ImageStorageSigner signer;
    private final ImageStorageGrantAuthorizer access;
    private final Semaphore slots = new Semaphore(4);

    public ImageStorageGrantService(ImageStorageSigner signer, ImageStorageGrantAuthorizer access) {
        this.signer = signer;
        this.access = access;
    }

    public ImageStorageGrant issue(ImageStorageGrantCommand command) {
        command.validate();
        if (!slots.tryAcquire()) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        try {
            access.requireAllowed(command);
            try {
                return signer.issue(command);
            } catch (ImageStorageException failure) {
                throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
            }
        } finally { slots.release(); }
    }
}
