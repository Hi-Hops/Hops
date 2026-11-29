package com.hihops.hops.image.service.port;

import com.hihops.hops.image.dto.ImageStorageGrantCommand;

/** 서명 전에 호출 업무의 현재 소유권·저장 상태를 확인한다. */
public interface ImageStorageGrantAuthorizer {
    void requireAllowed(ImageStorageGrantCommand command);
}
