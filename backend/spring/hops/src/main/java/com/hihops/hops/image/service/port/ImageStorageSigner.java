package com.hihops.hops.image.service.port;

import com.hihops.hops.image.dto.ImageStorageGrant;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;

/** 허용된 객체 작업의 단기 권한을 발급한다. 업무 접근 권한은 호출 서비스에서 검사한다. */
public interface ImageStorageSigner {
    ImageStorageGrant issue(ImageStorageGrantCommand command);
}
